package dev.paperplane.cli.devserver

import dev.paperplane.cli.Versions
import dev.paperplane.cli.config.DevMode
import dev.paperplane.cli.config.PaperPlaneConfig
import dev.paperplane.cli.devserver.instant.InstantBanner
import dev.paperplane.cli.gradle.GradleBridge
import dev.paperplane.cli.gradle.MetadataResult
import dev.paperplane.cli.gradle.ProjectMetadata
import dev.paperplane.cli.ipc.CompanionWire
import dev.paperplane.cli.plugins.ManagedPlugins
import dev.paperplane.cli.plugins.ModrinthClient
import dev.paperplane.cli.plugins.PluginCache
import dev.paperplane.cli.plugins.PluginLockfile
import dev.paperplane.cli.plugins.PluginResolver
import dev.paperplane.cli.server.JbrDownloader
import dev.paperplane.cli.server.LaunchSpec
import dev.paperplane.cli.server.PaperDownloader
import dev.paperplane.cli.server.PaperServerManager
import dev.paperplane.cli.server.PaperVersionResolver
import dev.paperplane.cli.ui.TerminalUI
import dev.paperplane.cli.ui.TerminalUI.PhaseEnd
import dev.paperplane.cli.util.JavaRuntimeUtil
import dev.paperplane.cli.util.formatDurationMs
import dev.paperplane.cli.watcher.FileWatcher
import java.io.File
import java.util.concurrent.LinkedBlockingQueue

/**
 * A startup condition the user has to fix before a dev server can run — an unsupported Paper
 * version, a host JVM below Paper's stated floor, an ineligible hot-reload setup.
 *
 * Its own type rather than [IllegalArgumentException] so `DevCommand` can render exactly these with
 * their own message and nothing else: the command's catch wraps the entire session, and
 * `IllegalArgumentException` is a common JDK supertype in there (`NumberFormatException`,
 * `URI.create`, every `require`). Catching that would dress a malformed download URL up as a
 * startup rejection and swallow its stack trace.
 */
class StartupRejectedException(message: String) : RuntimeException(message)

/**
 * The default [DevSession.paperJavaFloor]: Paper's stated Java floor, from Fill.
 *
 * The resolver is created on first ask and then reused, so the session's repeated lookups —
 * `checkJavaFloor` and, under `jbr: on`, `resolveJava` — share one memo and one HttpClient, while a
 * session that never asks pays for neither.
 */
private fun statedPaperJavaFloor(): (String) -> Int? {
  val resolver by lazy { PaperVersionResolver() }
  return { resolver.statedMinimumJava(it) }
}

internal class DevSession(
    config: PaperPlaneConfig,
    val ppDir: File,
    val gradle: GradleBridge,
    val downloader: PaperDownloader,
    val projectDir: File,
    val ui: TerminalUI,
    /**
     * Factory for the plugin resolver used by [syncDependencyPlugins]. Defaults to a real resolver
     * that hits Modrinth and writes to `.paperplane/cache/plugins/`. Tests inject a fake
     * resolver/cache pair so they can verify the wiring without network or filesystem downloads.
     */
    private val pluginResolverFactory: () -> PluginResolver = {
      PluginResolver(ModrinthClient(), PluginCache(File(ppDir, "cache/plugins")))
    },
    /**
     * Waits for the host to answer a load request. Injected so tests can supply a scripted waiter
     * (the render fixtures don't run a real companion, so a real waiter would block until timeout).
     */
    internal val loadResultWaiter: LoadResultWaiter = socketLoadResultWaiter(),
    /**
     * Paper's *stated* Java floor for a version, straight from Fill — null when Fill could not be
     * read at all.
     *
     * The null is load-bearing. "Fill says 25" and "we could not ask" are different facts, and
     * [checkJavaFloor] refuses to launch only on the first: the static fallback reports 21 for
     * every 1.x version, including the 1.18–1.20.4 range that genuinely runs on Java 17, so
     * throwing on a guessed floor would tell an offline user to install a JDK they don't need.
     *
     * Injected so tests can drive the check without network.
     */
    internal val paperJavaFloor: (String) -> Int? = statedPaperJavaFloor(),
    /** Downloads a JBR of the requested major, returning its binary. Injected for tests. */
    internal val jbrDownloader: (Int) -> File = { JbrDownloader(ui).download("$it") },
) {
  /**
   * Holds the current config. This is `var` because the reverse-sync of `server.ops` on shutdown
   * may update it (and persist it back to `paperplane.yml`) based on the companion plugin's runtime
   * auto-ops. All other config fields are treated as immutable for the lifetime of the session.
   */
  var config: PaperPlaneConfig = config
    private set

  /**
   * Why this session is not running the mode the user asked for. Set once by [demoteMode] during
   * startup mode selection, before any mode object exists; read by [showServerInfo] so the tier
   * report can state the demotion. Null for sessions running their requested mode.
   */
  internal var selectionReport: SelectionReport? = null
    private set

  /**
   * Demotes the session to [target] after a categorical rejection of the configured mode (consented
   * or `dev.fallback: auto`). Must run before mode dispatch — everything that keys behavior on
   * `config.dev.mode` (eligibility checks, mode-specific floors) reads the demoted value from here
   * on. The pre-demotion mode is preserved on the [selectionReport] for the tier report.
   */
  internal fun demoteMode(target: DevMode, rejections: List<ModeRejection>) {
    selectionReport = SelectionReport(config.dev.mode, rejections)
    config = config.copy(dev = config.dev.copy(mode = target))
  }

  companion object {
    private const val MAIN_LOOP_POLL_INTERVAL_MS = 1000L
    /**
     * How long to wait for the host to report the initial plugin load. Longer than a reload budget
     * because the first load races the tail of server startup (worlds, datapacks) on a cold JVM.
     */
    private const val INITIAL_LOAD_TIMEOUT_MS = 30_000L
  }

  /**
   * Build-config files watched alongside `src/`. A change in any of these regenerates `plugin.yml`
   * (commands/permissions block) or alters dependencies, so it must trigger a rebuild — the same
   * way a source edit does. Both Kotlin and Groovy DSL variants are listed; [FileWatcher] tolerates
   * the ones that don't exist on disk.
   */
  private val buildConfigFiles: List<File>
    get() =
        listOf(
            File(projectDir, "build.gradle.kts"),
            File(projectDir, "build.gradle"),
            File(projectDir, "settings.gradle.kts"),
            File(projectDir, "settings.gradle"),
            File(projectDir, "gradle.properties"),
        )

  /**
   * If any of [changedFiles] is one of our [buildConfigFiles], drop the cached Tooling API
   * connection so the next build/compile reconnects with a freshly-evaluated script.
   *
   * The Tooling API caches build-script evaluation on the
   * [ProjectConnection][org.gradle.tooling.ProjectConnection], so an in-session edit to
   * `build.gradle.kts` (e.g. removing a `commands { create("ping") }` block) doesn't propagate
   * until the connection is torn down — without this we'd keep regenerating stale `plugin.yml`s and
   * re-registering removed commands until the user restarts `ppl dev`.
   *
   * Source-only edits skip this entirely, so the fast path is unchanged.
   */
  internal fun maybeInvalidateGradleConnection(changedFiles: List<String>) {
    val buildConfigPaths =
        buildConfigFiles.map { FileWatcher.normalizePath(it.absolutePath) }.toSet()
    if (changedFiles.any { it in buildConfigPaths }) {
      gradle.close()
      cachedFastMeta = null
    }
  }

  private var cachedFastMeta: ProjectMetadata? = null

  /**
   * The `ppMetadataFast` result for the current build config — classes dirs, resources dir, runtime
   * classpath — cached for the session and dropped by [maybeInvalidateGradleConnection].
   *
   * One cache, deliberately. Both the instant lane and the hot-reload load request steer off these
   * paths, and a build-config edit (adding `kotlin("jvm")`, changing `sourceSets`) moves them. Two
   * caches meant one could refresh while the other kept sending a classes dir that no longer
   * receives output — the host would reload from a dead directory, report success, and the CLI
   * would confirm a baseline for code nobody is running.
   */
  internal fun fastMetadata(): ProjectMetadata? =
      cachedFastMeta ?: gradle.metadataFast().metadataOrNull?.also { cachedFastMeta = it }

  /** Test seam: pre-seed or clear the cache without running Gradle. */
  internal fun seedFastMetadata(metadata: ProjectMetadata?) {
    cachedFastMeta = metadata
  }

  /**
   * The live server + metadata pair shared between startup, fix recovery, and the main watch loop.
   */
  data class RunningState(val metadata: ProjectMetadata, val paperJar: File)

  /**
   * What a mode's [runStartup] produced. Modeled as a sealed type so the caller in `run()` handles
   * every case explicitly — in particular, `BuildFailed` signals that fix-recovery should be
   * entered and, on recovery success, control should return to `run()` so `runMainWatchLoop` can
   * take over. Prior to this refactor, fix-recovery was entered from inside `runStartup` via a
   * never-returning helper, which left the main watch loop permanently unreachable after an
   * initial-build failure.
   */
  sealed class StartupOutcome {
    data class Running(val state: RunningState) : StartupOutcome()

    /** Initial build failed — caller should enter fix recovery. */
    object BuildFailed : StartupOutcome()

    /**
     * Initial plugin load was rejected by the host (bad plugin.yml, probe failure, a crash in
     * onEnable, …). Recoverable: the fix is a source/config edit, so — like [BuildFailed] — the
     * caller enters fix recovery and keeps `ppl dev` alive rather than exiting.
     */
    object LoadFailed : StartupOutcome()

    /** Unrecoverable (metadata missing, server failed to start, proxy failed, etc.). */
    object Aborted : StartupOutcome()
  }

  /**
   * What [startServerAndReport] produced. Distinguishes a recoverable plugin-load failure (route to
   * fix recovery, keeping the session alive) from an unrecoverable server-start failure (abort).
   * Prior to this type both collapsed to a null return and every mode aborted `ppl dev` on a load
   * failure — so a plugin.yml typo killed the session instead of dropping into the same keep-alive
   * fix loop a compile error gets.
   */
  sealed class ServerStartResult {
    data class Running(val state: RunningState) : ServerStartResult()

    /** The host rejected/timed-out the load, or the server died mid-load — enter fix recovery. */
    object LoadFailed : ServerStartResult()

    /** Server process never became ready — abort. */
    object Aborted : ServerStartResult()

    /**
     * The live server when the start succeeded, else null. Convenience for fix-recovery callers.
     */
    val stateOrNull: RunningState?
      get() = (this as? Running)?.state
  }

  /** Result of an initial-build-and-resolve attempt used during startup or fix recovery. */
  sealed class BuildOutcome {
    data class Success(val paperJar: File) : BuildOutcome()

    object BuildFailed : BuildOutcome()
  }

  /** Result of a fix-watcher build attempt. */
  sealed class FixAttempt {
    data class Success(val metadata: ProjectMetadata, val paperJar: File) : FixAttempt()

    object BuildFailed : FixAttempt()
  }

  /**
   * The result of a [preflightMetadata] call, held for the next [resolveMetadata] to consume. The
   * cache is one-shot by design: mode selection runs metadata resolution moments before the mode's
   * own startup would, and only that immediate re-read may reuse the result — every later call (fix
   * recovery, restarts) must see fresh Gradle state.
   */
  private var preflightResult: MetadataResult? = null

  /**
   * Session-start metadata resolution for mode selection, before any mode object exists. Runs
   * [resolveMetadata] with its full UI framing and stashes the result so the dispatched mode's own
   * `resolveMetadata()` call returns it without a second Gradle invocation (and without re-printing
   * build errors the preflight already surfaced).
   */
  internal fun preflightMetadata(): MetadataResult = resolveMetadata().also { preflightResult = it }

  /**
   * Runs the metadata-resolution step inside a spinner and emits the appropriate framing for each
   * outcome:
   * - [MetadataResult.Success]: silently creates `.paperplane/`.
   * - [MetadataResult.PluginNotApplied]: prints the "ppl init / ppl create" hint and closes the
   *   gradle connection (caller will return without entering fix-recovery).
   * - [MetadataResult.TaskFailed]: prints "Build failed" with timing so the user sees the same UI
   *   they would for a build failure proper. Caller routes to fix-recovery.
   */
  fun resolveMetadata(): MetadataResult {
    preflightResult?.let {
      preflightResult = null
      return it
    }
    val started = System.currentTimeMillis()
    val result = ui.spin("Reading project metadata...") { gradle.metadata() }
    when (result) {
      is MetadataResult.Success -> {
        ppDir.mkdirs()
        pluginMainClass = result.metadata.mainClass
      }
      MetadataResult.PluginNotApplied -> {
        metadataResolutionError()
        gradle.close()
      }
      MetadataResult.TaskFailed -> {
        val duration = formatDuration(System.currentTimeMillis() - started)
        ui.error("Build failed", duration)
      }
    }
    return result
  }

  fun resolveMcVersion(metadata: ProjectMetadata): String {
    val mcVersion = config.server.version ?: metadata.paperApiVersion
    if (!Versions.isSupported(mcVersion)) {
      throw StartupRejectedException(
          "Paper $mcVersion is not supported by PaperPlane, which requires " +
              "Paper ${Versions.MIN_SUPPORTED_PAPER} or newer. " +
              "Please change your Paper version."
      )
    }
    targetMcVersion = mcVersion
    return mcVersion
  }

  /**
   * The Paper version this session targets, recorded by [resolveMcVersion].
   *
   * A session runs exactly one, so it is stored rather than threaded: [resolveJava] needs it to
   * size the `jbr: on` download but is reached from [launchSpec], which has no metadata in hand.
   * Null only before the first successful metadata read, which every path that forces [launchSpec]
   * runs first.
   */
  @Volatile private var targetMcVersion: String? = null

  /**
   * Paper's best-known Java floor for [mcVersion]: what Fill states, or the scheme's static floor
   * when Fill could not be read. Use this to *size* something; use [paperJavaFloor] directly when
   * the difference between a stated and a guessed floor matters.
   *
   * Live rather than hardcoded, because [Versions.minimumJava] only knows today's two lines: the
   * day Paper raises the floor again, a static answer would hand the user the bare
   * `UnsupportedClassVersionError` this exists to replace.
   */
  private fun requiredJava(mcVersion: String): Int =
      paperJavaFloor(mcVersion) ?: Versions.minimumJava(mcVersion)

  /**
   * The JVM that will host the dev server, known *without* resolving [launchSpec].
   *
   * Under `jbr: on` PaperPlane picks the runtime itself and downloads one matching the floor, so
   * there is nothing to verify — and asking would force the ~200MB JBR download during the build,
   * which [launchSpec] is lazy specifically to avoid. Every other setting names its binary up
   * front.
   */
  private fun plannedJavaBin(): String? =
      when (config.dev.jbr) {
        "on" -> null
        "auto",
        "off" -> "java"
        else -> config.dev.jbr
      }

  /**
   * Fails fast when the JVM that will host the dev server is older than the Paper it is about to
   * run. Paper's date-based line moved the floor to Java 25, and without this the server subprocess
   * dies with a bare `UnsupportedClassVersionError` that says nothing about which JDK to install.
   *
   * Advisory in one direction only, and the same asymmetry applies to the floor itself: a JVM we
   * cannot interrogate is allowed through rather than refused on a failed `java -version` parse,
   * and so is a JVM below a floor nobody *stated*. [paperJavaFloor] falls back to 21 for every 1.x
   * version when Fill is unreachable, but Paper 1.18–1.20.4 run on Java 17 — so a hard rejection
   * there would be a confident refusal built on a guess. Paper reports that case itself.
   */
  fun checkJavaFloor(mcVersion: String) {
    val javaBin = plannedJavaBin() ?: return
    val actual = JavaRuntimeUtil.majorVersion(javaBin) ?: return
    val stated =
        paperJavaFloor(mcVersion) ?: return warnUnconfirmedFloor(mcVersion, javaBin, actual)
    if (actual >= stated) return
    throw StartupRejectedException(
        "Paper $mcVersion requires Java $stated, but $javaBin is Java $actual. " +
            "Install a JDK $stated+ and put it on your PATH, set `dev.jbr: on` in " +
            "paperplane.yml to let PaperPlane fetch one, or point `dev.jbr` at a " +
            "Java $stated+ binary."
    )
  }

  /** The soft half of [checkJavaFloor]: say so, then let Paper have the final word. */
  private fun warnUnconfirmedFloor(mcVersion: String, javaBin: String, actual: Int) {
    val guessed = Versions.minimumJava(mcVersion)
    if (actual >= guessed) return
    ui.block {
      warning("Paper $mcVersion may need Java $guessed, but $javaBin is Java $actual")
      status("Could not reach the Paper API to confirm — starting anyway.")
    }
  }

  private val modeSelector = ModeSelector()

  /**
   * The restart-mode dev server's `plugins/` directory — the one [ModeSelector] scans for
   * hand-dropped jars during session-start selection and in-session enforcement. Best-effort: it
   * may not exist yet on a first run.
   */
  internal val serverPluginsDir: File
    get() = File(ppDir, "server/plugins")

  /**
   * The in-session backstop for hot-reload's categorical rejections — the Paper version floor
   * (1.19.3, the version that introduced `ConfiguredPluginClassLoader`) and the curated
   * can't-late-load dependency list, both via [ModeSelector]. Session-start selection runs the same
   * rules with a consent flow; this enforcement catches what selection couldn't see (a broken
   * initial build resolving mid-session in fix recovery) or what changed under it (a build edit
   * adding a curated dependency). Fail fast with an actionable message instead of letting the
   * companion's probe reject the load deep into startup. Restart and blue-green deploy natively and
   * are unaffected — including sessions already demoted to them.
   */
  fun enforceHotReloadEligibility(metadata: ProjectMetadata) {
    if (config.dev.mode != DevMode.HOT_RELOAD) return
    val rejections =
        modeSelector.rejections(
            DevMode.HOT_RELOAD,
            config,
            metadata,
            serverPluginsDir,
        )
    if (rejections.isEmpty()) return
    throw StartupRejectedException(
        "Hot-reload is unavailable — " +
            rejections.joinToString("; ") { "${it.matchedBy}: ${it.reason}" } +
            ". Use `dev.mode: restart` or `blue-green`, or set `dev.fallback: auto` " +
            "and restart `ppl dev` to fall back automatically."
    )
  }

  /**
   * Runs the initial build + Paper download. Returns [BuildOutcome.Success] with the resolved Paper
   * jar on success, or [BuildOutcome.BuildFailed] if the build failed. Emits directly into the
   * caller's phase; never touches block lifecycle.
   */
  fun initialBuild(
      metadata: ProjectMetadata,
      serverManager: PaperServerManager,
  ): BuildOutcome {
    val buildStart = System.currentTimeMillis()
    serverManager.ipc.sendStatus(CompanionWire.STATE_BUILDING)
    val buildSuccess = ui.spin("Building...") { gradle.build() }
    val buildDuration = formatDuration(System.currentTimeMillis() - buildStart)

    if (!buildSuccess) {
      ui.error("Build failed", buildDuration)
      serverManager.ipc.sendStatus(CompanionWire.STATE_ERROR, message = "Build failed")
      return BuildOutcome.BuildFailed
    }
    ui.success("Build succeeded", buildDuration)

    val mcVersion = resolveMcVersion(metadata)
    checkJavaFloor(mcVersion)
    enforceHotReloadEligibility(metadata)
    val paperJar = downloadPaper(mcVersion)
    return BuildOutcome.Success(paperJar)
  }

  fun downloadPaper(mcVersion: String): File =
      ui.spin("Downloading Paper $mcVersion...") { downloader.download(mcVersion) }

  /**
   * Reconciles `server.plugins` from config with the on-disk lockfile, downloads any missing JARs,
   * copies them into the server plugins directory, and prunes removed entries. Writes the (possibly
   * updated) lockfile back to disk. Emits a "Plugins" summary line when plugins are present; stays
   * silent when the list is empty. Shows a spinner only when a network call is actually needed —
   * the "offline resilience" design goal.
   */
  internal fun syncDependencyPlugins(serverManager: PaperServerManager) {
    val deps = config.server.plugins
    if (deps.isEmpty()) {
      // Still prune — user may have removed the last plugin entry.
      ManagedPlugins.prune(serverManager.serverDir, emptySet())
      PluginLockfile.delete(projectDir)
      return
    }
    val mcVersion = config.server.version
    val resolver = pluginResolverFactory()
    val previous = PluginLockfile.load(projectDir)

    // Show a spinner only when the lockfile is incomplete or stale relative to config — that's
    // the path that may hit Modrinth. When everything is already locked, sync() reduces to a
    // file-existence + SHA verify per entry, which is microseconds and silent is better than
    // flash-of-spinner.
    val mayHitNetwork = deps.any { dep ->
      val existing = previous.find(dep.slug)
      existing == null ||
          (dep.version != null && dep.version != existing.version) ||
          dep.source.key != existing.source
    }

    val result =
        if (mayHitNetwork) {
          ui.spin("Resolving plugins...") { resolver.sync(deps, previous, mcVersion) }
        } else {
          resolver.sync(deps, previous, mcVersion)
        }

    if (result.lockfile != previous) {
      PluginLockfile.save(projectDir, result.lockfile)
    }
    val pluginsDir = File(serverManager.serverDir, "plugins")
    ManagedPlugins.copyJars(result.jars, pluginsDir)
    ManagedPlugins.prune(serverManager.serverDir, result.jars.map { it.name }.toSet())

    if (result.summary.isNotEmpty()) {
      ui.info("Plugins", result.summary.joinToString(", "))
    }
  }

  /**
   * Emits the three-line server summary (address / plugin / mode). Caller is inside a phase; this
   * function commits whatever the phase has emitted so far (build/server-ready lines) into a
   * separate visual sub-block above, then appends the info lines into a fresh sub-block.
   *
   * An armed instant lane rides the mode line as a suffix; a lane that was asked for and could not
   * arm gets a warning of its own, because that is the one instant state the user did not choose.
   *
   * A demoted session ([selectionReport] set) gets a warning naming the requested mode and what
   * rejected it — the standing tier-report rule: the tool always states which mode it chose and
   * why, and a demotion the user consented to at startup must still be visible next to the server
   * info they scroll back to.
   */
  fun showServerInfo(
      metadata: ProjectMetadata,
      serverAddress: String,
      modeLabel: String,
      instant: InstantBanner = InstantBanner.Disabled,
  ) {
    ui.nextSection()
    ui.info("Server:", serverAddress)
    ui.info("Plugin:", "${metadata.pluginName} v${metadata.version}")
    ui.info("Mode:", if (instant is InstantBanner.Armed) "$modeLabel + instant" else modeLabel)
    selectionReport?.let { report ->
      val causes = report.rejections.joinToString("; ") { it.matchedBy }
      ui.warning("Demoted from ${report.requested.label} for this session — $causes")
    }
    if (instant is InstantBanner.Unavailable) {
      ui.warning("Instant unavailable — ${instant.reason}; changes take a full reload")
    }
  }

  /**
   * Blocks on the fix-recovery file watcher until either (a) [onFix] returns a non-null
   * [RunningState] (the fix landed and a live server is ready to hand off to the main watch loop),
   * or (b) the thread is interrupted (Ctrl+C shutdown). On interrupt, [onShutdown] runs and the
   * function returns null. On successful recovery, the returned [RunningState] should be passed to
   * [runMainWatchLoop] so normal rebuild iteration resumes.
   *
   * Prior to this refactor this function was named `runFixWatcher`, blocked on `while (true)
   * Thread.sleep(...)` forever, and had no way to return a recovered state. That left all three
   * dev-server modes permanently stuck under the fix-recovery callback after an initial- build
   * failure — defeating hot-reload, defeating blue-green, and hiding the main-loop health check.
   * The blocking queue below is the handoff channel that replaces the broken sleep loop.
   */
  fun runFixRecoveryAndWait(
      onShutdown: () -> Unit,
      onFix: TerminalUI.(changedFiles: List<String>) -> RunningState?,
  ): RunningState? {
    val srcDir = File(projectDir, "src")
    val recovered = LinkedBlockingQueue<RunningState>(1)
    val watcher =
        FileWatcher(srcDir, config.dev.debounceMs, extraFiles = buildConfigFiles) { changedFiles ->
          maybeInvalidateGradleConnection(changedFiles)
          ui.phase {
            val shortName = changedFiles.firstOrNull()?.let { File(it).name } ?: "files"
            change("Change detected: $shortName")
            val state = onFix(changedFiles)
            if (state != null) {
              recovered.offer(state)
              PhaseEnd.None // caller opens its own watching footer post-handoff
            } else {
              PhaseEnd.Waiting
            }
          }
        }
    watcher.start()

    return try {
      recovered.take()
    } catch (_: InterruptedException) {
      onShutdown()
      null
    } finally {
      watcher.stop()
    }
  }

  /**
   * Runs a fix-watcher iteration body: rebuild, download the Paper jar if needed, return a
   * [FixAttempt] describing the outcome. Emits directly into the current phase.
   */
  fun handleFixAttempt(serverManager: PaperServerManager?): FixAttempt {
    val buildStart = System.currentTimeMillis()
    serverManager?.ipc?.sendStatus(CompanionWire.STATE_BUILDING)
    val buildSuccess = gradle.build()
    val buildDuration = formatDuration(System.currentTimeMillis() - buildStart)

    if (!buildSuccess) {
      ui.error("Build failed", buildDuration)
      return FixAttempt.BuildFailed
    }
    ui.success("Build succeeded", buildDuration)

    val metadata = gradle.metadata().metadataOrNull ?: return FixAttempt.BuildFailed
    return try {
      val mcVersion = resolveMcVersion(metadata)
      checkJavaFloor(mcVersion)
      enforceHotReloadEligibility(metadata)
      FixAttempt.Success(metadata, downloader.download(mcVersion))
    } catch (
        @Suppress("TooGenericExceptionCaught") // The fix loop runs on the watcher thread: an
        // escaping throw (unsupported version, floor violation, download failure) would kill the
        // watcher and hang the session. Surface the message and keep waiting for the next edit.
        e: Exception) {
      ui.error(e.message ?: "Fix attempt failed: ${e.javaClass.simpleName}")
      FixAttempt.BuildFailed
    }
  }

  /**
   * Blocks on the main file watcher. On every change, wraps [onChanged] in a phase with an
   * automatic "Change detected" prefix. [healthCheck] runs between phases and can emit an error
   * into the pinned watching footer if it decides to exit the loop.
   *
   * [onForceSwap] is the instant tier's manual escape hatch: when non-null, a line-buffered stdin
   * listener runs alongside the watcher, and typing `s`⏎ triggers a full swap of the current build
   * — the user-side reset to ground truth when in-place patches leave them in doubt. Rebuilds are
   * serialized on one lock, so a forced swap and a file-change rebuild can never interleave their
   * phases.
   */
  fun runMainWatchLoop(
      onChanged: TerminalUI.(changedFiles: List<String>) -> PhaseEnd,
      healthCheck: () -> Boolean,
      cleanup: () -> Unit,
      onForceSwap: (TerminalUI.() -> PhaseEnd)? = null,
  ) {
    val srcDir = File(projectDir, "src")
    val rebuildLock = Any()
    val watcher =
        FileWatcher(srcDir, config.dev.debounceMs, extraFiles = buildConfigFiles) { changedFiles ->
          synchronized(rebuildLock) {
            maybeInvalidateGradleConnection(changedFiles)
            ui.phase {
              val shortName = changedFiles.firstOrNull()?.let { File(it).name } ?: "files"
              val extra = if (changedFiles.size > 1) " (+${changedFiles.size - 1} more)" else ""
              change("Change detected: $shortName$extra")
              onChanged(changedFiles)
            }
          }
        }
    watcher.start()
    if (onForceSwap != null) startForceSwapListener(rebuildLock, onForceSwap)

    try {
      while (true) {
        Thread.sleep(MAIN_LOOP_POLL_INTERVAL_MS)
        if (!healthCheck()) {
          break
        }
      }
    } catch (_: InterruptedException) {} finally {
      watcher.stop()
      cleanup()
      ui.clearPinnedFooter()
    }
  }

  /**
   * Daemon thread reading stdin line-buffered (`s`⏎ — no raw mode, so Ctrl+C keeps working). EOF
   * (closed stdin — piped/headless runs) ends the listener quietly. The thread is a daemon and
   * blocks harmlessly on stdin across the session; it dies with the process.
   */
  private fun startForceSwapListener(rebuildLock: Any, onForceSwap: TerminalUI.() -> PhaseEnd) {
    Thread(
            {
              while (true) {
                val line =
                    try {
                      readlnOrNull() ?: break
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                      // Detached/unreadable stdin — the escape hatch just isn't available.
                      ui.status("Force-swap key disabled: stdin unreadable (${e.message})")
                      break
                    }
                if (!line.trim().equals("s", ignoreCase = true)) continue
                // The rebuild is caught per keypress, not around the loop: a throw from one forced
                // swap used to kill the listener thread outright, silently removing the escape
                // hatch for the rest of the session with nothing printed.
                try {
                  synchronized(rebuildLock) {
                    ui.phase {
                      change("Manual full swap requested")
                      onForceSwap()
                    }
                  }
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                  ui.error("Manual full swap failed: ${e.javaClass.simpleName}: ${e.message}")
                }
              }
            },
            "instant-force-swap",
        )
        .apply {
          isDaemon = true
          start()
        }
  }

  /**
   * Starts a Paper server and emits the standard cleanupStale → configure → deploy plugin/companion
   * → start → awaitReady → success/error ribbon. Used by initial startup in all three modes and by
   * the fix-recovery callback. Returns a [ServerStartResult]: [ServerStartResult.Running] on
   * success, [ServerStartResult.LoadFailed] when the host rejects the plugin load (recoverable via
   * fix recovery), or [ServerStartResult.Aborted] when the server never came up.
   *
   * [hotReload] selects the deploy strategy. When true, the jar is staged out of Paper's sight
   * ([PaperServerManager.stagePlugin]) and handed to the companion host via a [LoadRequest] whose
   * result is awaited — so a rejected load surfaces at startup. When false (restart/blue-green),
   * the jar is dropped into `plugins/` ([PaperServerManager.copyPluginToPluginsDir]) and Paper
   * loads it natively; no LoadRequest is written and the ready signal is the whole story.
   *
   * The JVM launch itself always uses the session-wide [launchSpec] — javaBin, JBR flags, and the
   * redefinition agent are identical for every server in every mode by construction.
   *
   * Optional parameters let each mode tailor the flow:
   * - [extraConfigure] runs immediately after [PaperServerManager.configure] and before the plugin
   *   deploy. BlueGreenMode uses it to inject [PaperServerManager.configureVelocityForwarding],
   *   which must overwrite paper-global.yml that `configure()` just wrote.
   * - [spinLabel] is the spinner message while waiting for the server. Defaults to the standard
   *   "Starting Paper <mcVersion> server..." string.
   * - [readyMessage] is the success banner. Defaults to "Paper <mcVersion> server ready".
   */
  fun startServerAndReport(
      serverManager: PaperServerManager,
      metadata: ProjectMetadata,
      paperJar: File,
      hotReload: Boolean = false,
      spinLabel: String = "Starting Paper ${resolveMcVersion(metadata)} server...",
      readyMessage: String = "Paper ${resolveMcVersion(metadata)} server ready",
      extraConfigure: (PaperServerManager) -> Unit = {},
  ): ServerStartResult {
    serverManager.cleanupStale()
    serverManager.configure(config.server)
    extraConfigure(serverManager)
    val builtJar = File(projectDir, metadata.jarPath)
    // Deploy differs by mode. Hot-reload stages the jar out of Paper's sight and lets the companion
    // host load it (so the companion must inherit the user's depends). Restart/blue-green drop the
    // jar into plugins/ and let Paper load it natively — no host, no LoadRequest, no depend
    // rewrite.
    val stagedJarPath: String? =
        if (hotReload) {
          // A jar left in plugins/ by a previous restart/blue-green session would be natively
          // loaded alongside the host's staged copy — two live instances, one running stale code.
          serverManager.removeDeployedPlugin(builtJar.name)
          val staged = serverManager.stagePlugin(builtJar)
          serverManager.copyCompanion(depend = metadata.depend, softdepend = metadata.softdepend)
          staged
        } else {
          serverManager.copyPluginToPluginsDir(builtJar)
          serverManager.copyCompanion()
          null
        }
    syncDependencyPlugins(serverManager)

    val serverStart = System.currentTimeMillis()
    // start() clears the previous run's handshake file and companion-error flag itself, so a
    // crashed session's leftovers can't be consumed as fresh.
    serverManager.start(paperJar, launchSpec)
    val readiness = ui.spin(spinLabel) { serverManager.awaitReady() }
    val serverDuration = formatDuration(System.currentTimeMillis() - serverStart)
    if (!readiness.isReady) {
      ui.readinessFailed("Server failed to start", serverDuration, readiness)
      serverManager.ipc.sendStatus(
          CompanionWire.STATE_ERROR,
          message = readiness.asBroadcast("Server failed to start"),
      )
      return ServerStartResult.Aborted
    }

    // Native modes (no staged jar): Paper already loaded the plugin from plugins/ during boot.
    // There is no host to send a LoadRequest to and nothing to await — the ready signal is the
    // whole story.
    if (stagedJarPath == null) {
      ui.success(readyMessage, serverDuration)
      serverManager.ipc.sendStatus(CompanionWire.STATE_READY, duration = serverDuration)
      return ServerStartResult.Running(RunningState(metadata, paperJar))
    }

    // Companion is up and probed. Hand it the staged plugin to load, then wait for and consume the
    // result — this is what makes a rejected load (probe failure, unsupported plugin shape) visible
    // at startup instead of silently limping on.
    return awaitInitialHotReloadLoad(
        serverManager,
        metadata,
        paperJar,
        stagedJarPath,
        readyMessage,
        serverDuration,
    )
  }

  /**
   * Hot-reload only: writes the initial [LoadRequest] and awaits the host's result, mapping it to a
   * [ServerStartResult]. A rejected/timed-out load stops the server and returns
   * [ServerStartResult.LoadFailed] so fix recovery can keep the session alive on the next edit.
   */
  private fun awaitInitialHotReloadLoad(
      serverManager: PaperServerManager,
      metadata: ProjectMetadata,
      paperJar: File,
      stagedJarPath: String,
      readyMessage: String,
      serverDuration: String,
  ): ServerStartResult {
    val requestId = sendInitialLoadRequest(serverManager, metadata, stagedJarPath)
    val loadResult =
        ui.spin("Loading ${metadata.pluginName}...") {
          loadResultWaiter.await(serverManager, requestId, INITIAL_LOAD_TIMEOUT_MS)
        }
    return when (loadResult) {
      is LoadWaitResult.Ok -> {
        ui.renderLeakWarnings(loadResult.report)
        ui.success("Plugin loaded")
        ui.success(readyMessage, serverDuration)
        serverManager.ipc.sendStatus(CompanionWire.STATE_READY, duration = serverDuration)
        ServerStartResult.Running(RunningState(metadata, paperJar))
      }
      is LoadWaitResult.Failed -> {
        ui.error("Plugin failed to load: ${loadResult.message}")
        loadFailureHint(loadResult)?.let { ui.status(it) }
        serverManager.ipc.sendStatus(CompanionWire.STATE_ERROR, message = "Plugin load failed")
        // A rejected load is recoverable via a source/config edit — stop the just-started server so
        // no stale instance lingers while the user fixes it, and let fix recovery keep the session
        // alive (a fresh server is started on the next successful rebuild).
        serverManager.stop()
        ServerStartResult.LoadFailed
      }
      LoadWaitResult.TimedOut -> {
        ui.error("Timed out waiting for the plugin to load")
        loadFailureHint(loadResult)?.let { ui.status(it) }
        serverManager.ipc.sendStatus(
            CompanionWire.STATE_ERROR,
            message = "Plugin load timed out",
        )
        serverManager.stop()
        ServerStartResult.LoadFailed
      }
      LoadWaitResult.ServerExited -> {
        ui.error("Server exited while loading the plugin")
        loadFailureHint(loadResult)?.let { ui.status(it) }
        // Server process is already dead — nothing to stop; recover on the next edit.
        ServerStartResult.LoadFailed
      }
    }
  }

  /** Sends the initial [LoadRequest] over the companion socket; returns its requestId. */
  private fun sendInitialLoadRequest(
      serverManager: PaperServerManager,
      metadata: ProjectMetadata,
      stagedJarPath: String,
  ): String {
    val requestId = newRequestId()
    serverManager.ipc.sendLoadRequest(
        LoadRequest(
            requestId = requestId,
            jarPath = stagedJarPath,
            pluginName = metadata.pluginName,
            classesDirs = metadata.effectiveClassesDirs,
            resourcesDir = metadata.resourcesDir,
            runtimeClasspath = metadata.runtimeClasspath,
            leakDiagnostics = leakDiagnosticsWireValue(),
        )
    )
    return requestId
  }

  /** The `dev.leak-diagnostics` config value in its wire form, carried on load requests. */
  internal fun leakDiagnosticsWireValue(): String = config.dev.leakDiagnostics.name.lowercase()

  /**
   * Reverse-sync of auto-opped players from the running server's `ops.json` back into
   * `paperplane.yml`. The companion plugin ops joining players via Bukkit API at runtime; Paper
   * persists that to `ops.json`. This walks the file, unions the names with `config.server.ops`
   * (preserving order; existing names keep their position, new names are appended), and if the set
   * changed, rewrites `paperplane.yml`. Best-effort — any failure is swallowed silently because
   * this runs during shutdown when there's no meaningful error path.
   *
   * Idempotent: safe to call multiple times from different shutdown paths.
   */
  fun syncOpsBackToConfig(serverManager: PaperServerManager) {
    try {
      val liveNames = serverManager.readOpNames()
      if (liveNames.isEmpty()) return
      val existing = config.server.ops
      val existingSet = existing.toSet()
      val banned = config.server.opBanlist.toSet()
      // Exclude existing names (already in list) and banned names (must never be auto-added).
      val newNames = liveNames.filter { it !in existingSet && it !in banned }
      if (newNames.isEmpty()) return
      val merged = existing + newNames
      val updated = config.copy(server = config.server.copy(ops = merged))
      PaperPlaneConfig.save(projectDir, updated)
      config = updated
    } catch (_: Exception) {
      // Best effort — shutdown path must not fail.
    }
  }

  fun formatDuration(ms: Long): String = formatDurationMs(ms)

  /**
   * The plugin main class from the last successful [resolveMetadata], for [launchSpec]'s agent
   * package filter. Null only if no metadata ever resolved, in which case no server ever starts.
   */
  private var pluginMainClass: String? = null

  /**
   * The launch identity for every server this session starts, in every mode and every recovery
   * path. Built lazily exactly once ([resolveJava] may download JBR under `jbr: on`, so it must not
   * run before the first server actually starts) and never rebuilt — the structural form of the
   * "mirror the args" invariant.
   *
   * The laziness is also what makes [pluginMainClass] available: every start path runs
   * [resolveMetadata] first, so the agent's package filter is resolved by the time the first server
   * launches. A main class that moved package mid-session keeps the original filter, and its
   * classes then simply have no load record — a refusal and a normal swap, never a wrong patch.
   */
  val launchSpec: LaunchSpec by lazy {
    val runtime = resolveJava()
    LaunchSpec.build(
        runtime.bin,
        runtime.isJbr,
        config.server.jvmArgs,
        recordedPackages = pluginMainClass?.let(LaunchSpec::recordedPackagesFor).orEmpty(),
    )
  }

  data class JavaRuntime(val bin: String, val isJbr: Boolean)

  fun resolveJava(): JavaRuntime {
    return when (config.dev.jbr) {
      "auto" -> JavaRuntime("java", checkIsJbr("java"))
      "on" -> {
        // Must match the targeted Paper's floor. Downloading a fixed JBR 21 here would hand
        // Paper 26.x a JVM it refuses to start on, and the resulting error would tell the user to
        // point `dev.jbr` somewhere better — advice that cannot apply, because under `jbr: on`
        // PaperPlane chose the runtime. Read straight off the session's target version, so it
        // cannot drift from whatever ran last.
        val target = targetMcVersion?.let(::requiredJava) ?: Versions.JAVA_LEGACY
        runCatching {
              val javaBin = ui.spin("Downloading JBR $target...") { jbrDownloader(target) }
              JavaRuntime(javaBin.absolutePath, true)
            }
            // JetBrains publishes JBR per JDK line and lags new releases, so there may be no build
            // at the floor yet. Hot-swap is a bonus; running at all is not. Fall back to PATH when
            // it clears the floor, rather than stranding the session on a runtime that cannot
            // exist.
            .getOrElse { failure ->
              val hostMajor = JavaRuntimeUtil.majorVersion("java")
              if (hostMajor == null || hostMajor < target) throw failure
              ui.status("No JBR for Java $target — using PATH java ($hostMajor), without hot-swap")
              JavaRuntime("java", checkIsJbr("java"))
            }
      }
      "off" -> JavaRuntime("java", false)
      else -> JavaRuntime(config.dev.jbr, checkIsJbr(config.dev.jbr))
    }
  }

  private fun metadataResolutionError() {
    ui.error("Could not read project metadata.")
    ui.info("ppl init", "add PaperPlane to an existing project")
    ui.info("ppl create", "scaffold a new plugin")
  }

  private fun checkIsJbr(javaBin: String): Boolean = JavaRuntimeUtil.checkIsJbr(javaBin)
}
