package dev.paperplane.cli.server

import com.charleskorn.kaml.YamlMap
import dev.paperplane.cli.config.ServerConfig
import dev.paperplane.cli.ipc.CompanionClient
import dev.paperplane.cli.ipc.CompanionSocketFile
import dev.paperplane.cli.ipc.CompanionWire
import dev.paperplane.cli.ipc.ProtocolTee
import dev.paperplane.cli.plugins.atomicMoveOrFallback
import dev.paperplane.cli.ui.TerminalUI
import java.io.File
import java.io.IOException

open class PaperServerManager(
    val serverDir: File,
    private val downloader: PaperDownloader,
    private val ui: TerminalUI,
    private val port: Int = DEFAULT_PORT,
    /** When true, every companion socket message is teed to `.paperplane/protocol-log.ndjson`. */
    private val protocolLog: Boolean = false,
) {
  companion object {
    internal const val DEFAULT_PORT = 25565
    private const val GRACEFUL_STOP_TIMEOUT_SECONDS = 30L
    private const val SIGTERM_TIMEOUT_SECONDS = 5L
    private const val FORCE_STOP_TIMEOUT_SECONDS = 2L
    private const val SAVE_TIMEOUT_MS = 10_000L
    private const val SERVER_READY_TIMEOUT_MS = 120_000L

    /**
     * The flag the companion writes when it fails to enable — the one companion→CLI signal that
     * stays on disk, because a companion that failed to construct its socket endpoint has no
     * connection to report over. Polled by [awaitReady]'s dial loop; cleared before each start.
     */
    internal fun companionErrorFlag(serverDir: File): File =
        File(serverDir, ".paperplane/companion-error")
  }

  private var process: Process? = null
  private var processStdin: java.io.OutputStream? = null

  // The socket connection to this server's companion. Created fresh by each start() (the CLI owns
  // the connection and re-dials per server run); closed by stop(). Null before the first start and
  // in tests that fake this manager.
  private var companion: CompanionClient? = null

  /** A fresh client for this server's companion, teeing the protocol when `protocolLog` is on. */
  private fun newCompanionClient(): CompanionClient =
      CompanionClient(serverDir, if (protocolLog) ProtocolTee.forServer(serverDir) else null)

  // True from the moment a stop is requested until the next start. Distinguishes an intentional
  // shutdown (mode-driven restarts, cleanup) from the process dying on its own — see
  // [hasExitedUnexpectedly].
  @Volatile private var stopRequested = false
  private val pluginsDir = File(serverDir, "plugins")
  private val gson = com.google.gson.Gson()

  /**
   * The most recently merged `paper-global.yml` contents, captured by [configure]. Used by
   * [configureVelocityForwarding] so it can layer velocity settings on top of the user's
   * paperGlobal overrides without round-tripping through the filesystem.
   */
  private var lastPaperGlobalYml: String = ServerConfigs.paperGlobalYml

  /**
   * When true, log lines from this server's output thread are dropped instead of forwarded to the
   * TUI. Used by blue-green mode to silence the standby server while it's pre-warmed — otherwise
   * both backends' logs would interleave in the CLI output.
   */
  @Volatile var logSuppressed: Boolean = false

  /**
   * Cleans up stale state from a previous run that wasn't shut down cleanly. Kills any process
   * occupying the server port and removes world lock files.
   */
  open fun cleanupStale() {
    killProcessOnPort(port)
    // Remove stale session.lock files from world directories
    if (serverDir.exists()) {
      serverDir
          .listFiles()
          ?.filter { it.isDirectory }
          ?.forEach { dir ->
            val lock = File(dir, "session.lock")
            if (lock.exists()) lock.delete()
          }
    }
  }

  open fun configure(serverConfig: ServerConfig = ServerConfig()) {
    serverDir.mkdirs()
    pluginsDir.mkdirs()
    // paperplane.yml is the source of truth for all server configuration. Every configure() call
    // rewrites these files from the in-memory config, so direct edits in .paperplane/server/ are
    // not supported — change paperplane.yml instead.
    File(serverDir, ServerConfigs.SERVER_PROPERTIES_FILE)
        .writeText(ServerConfigs.serverProperties(port, serverConfig.properties))
    File(serverDir, ServerConfigs.BUKKIT_YML_FILE).writeText(ServerConfigs.bukkitYml)
    File(serverDir, ServerConfigs.SPIGOT_YML_FILE).writeText(ServerConfigs.spigotYml)
    val paperConfigDir = File(serverDir, ServerConfigs.PAPER_CONFIG_DIR).apply { mkdirs() }
    // Only paper-global's merge result is captured — configureVelocityForwarding() needs it to
    // layer velocity settings on top without re-reading the file. paper-world-defaults has no
    // such follow-up, so its return value is discarded.
    lastPaperGlobalYml =
        writeMerged(
            paperConfigDir,
            ServerConfigs.PAPER_GLOBAL_YML_FILE,
            ServerConfigs.paperGlobalYml,
            serverConfig.paperGlobal,
        )
    writeMerged(
        paperConfigDir,
        ServerConfigs.PAPER_WORLD_DEFAULTS_YML_FILE,
        ServerConfigs.paperWorldDefaultsYml,
        serverConfig.paperWorldDefaults,
    )
    val banned = serverConfig.opBanlist.toSet()
    OpsFiles.writeOps(serverDir, serverConfig.ops.filter { it !in banned })
    OpsFiles.writeBanlist(serverDir, serverConfig.opBanlist)
  }

  /**
   * Merges [override] on top of [base] and writes the result to `[dir]/[name]`. Returns the merged
   * YAML so callers can cache it in memory instead of re-reading the file.
   */
  private fun writeMerged(dir: File, name: String, base: String, override: YamlMap?): String {
    val merged = YamlDeepMerge.merge(base, override)
    File(dir, name).writeText(merged)
    return merged
  }

  /**
   * Reads current op names from `ops.json` in this server's directory. Returns an empty list if the
   * file is missing or malformed. Used for reverse-sync of auto-opped players back into
   * `paperplane.yml`.
   */
  fun readOpNames(): List<String> = OpsFiles.readOpNames(serverDir)

  open fun configureVelocityForwarding(secret: String) {
    val paperConfigDir = File(serverDir, ServerConfigs.PAPER_CONFIG_DIR).apply { mkdirs() }
    // Layer velocity forwarding on top of the in-memory paper-global.yml that configure() just
    // built. Using [lastPaperGlobalYml] (not re-reading from disk) keeps user's paperGlobal
    // overrides without an unnecessary file round-trip. proxies.velocity.* is PaperPlane-managed
    // and must always win.
    val merged = YamlDeepMerge.merge(lastPaperGlobalYml, velocityOverlay(secret))
    File(paperConfigDir, ServerConfigs.PAPER_GLOBAL_YML_FILE).writeText(merged)
    lastPaperGlobalYml = merged
  }

  private fun velocityOverlay(secret: String): YamlMap {
    // Escape backslashes and double quotes so a pathological secret can't produce malformed YAML
    // or inject extra keys. The secret is internally generated today, but belt-and-braces keeps
    // this safe if the source ever changes.
    val escaped = secret.replace("\\", "\\\\").replace("\"", "\\\"")
    return yamlMap(
        """
        proxies:
          velocity:
            enabled: true
            online-mode: true
            secret: "$escaped"
        """
            .trimIndent() + "\n"
    )
  }

  fun downloadServer(mcVersion: String): File {
    return downloader.download(mcVersion)
  }

  /**
   * Stages the user's plugin JAR in `.paperplane/staged/`. Paper never sees this directory — the
   * companion (acting as host) loads the JAR via `InnerPluginHost`. Returns the absolute path. Used
   * by hot-reload mode.
   */
  open fun stagePlugin(jarPath: File): String =
      atomicCopyInto(File(serverDir, ".paperplane/staged"), jarPath).absolutePath

  /**
   * Copies the user's plugin JAR straight into `plugins/` so Paper loads it natively via its own
   * `PluginClassLoader`. Used by restart and blue-green mode, which are "compatible with
   * everything" (any Paper version, STARTUP plugins, `paper-plugin.yml`, NMS) precisely because
   * they don't route the plugin through the companion host. Atomic tmp + move so Paper never scans
   * a half-written jar.
   *
   * Records the deployed jar name so a later deploy under a different name (a version bump changes
   * the artifact filename) or a mode switch to hot-reload can remove it — a leftover copy in
   * `plugins/` would be loaded by Paper alongside the new one and rejected as a duplicate plugin,
   * or silently run stale code.
   */
  open fun copyPluginToPluginsDir(jarPath: File) {
    val record = deployedPluginRecord()
    val previous = if (record.isFile) record.readText().trim().takeIf { it.isNotEmpty() } else null
    if (previous != null && previous != jarPath.name) {
      File(pluginsDir, previous).delete()
    }
    atomicCopyInto(pluginsDir, jarPath)
    record.parentFile.mkdirs()
    record.writeText(jarPath.name)
  }

  /**
   * Removes a natively-deployed user jar from `plugins/`. Hot-reload calls this before starting: it
   * stages the jar for the companion host instead, and a jar left in `plugins/` by a previous
   * restart/blue-green session would be natively loaded alongside the host's copy — two live
   * instances, the native one running stale code. [currentJarName] is deleted as well to cover jars
   * deployed before the record existed.
   */
  open fun removeDeployedPlugin(currentJarName: String) {
    val record = deployedPluginRecord()
    if (record.isFile) {
      record.readText().trim().takeIf { it.isNotEmpty() }?.let { File(pluginsDir, it).delete() }
      record.delete()
    }
    File(pluginsDir, currentJarName).delete()
  }

  private fun deployedPluginRecord(): File = File(serverDir, ".paperplane/deployed-plugin")

  private fun atomicCopyInto(destDir: File, jar: File): File {
    destDir.mkdirs()
    val target = File(destDir, jar.name)
    val temp = File(destDir, ".${jar.name}.tmp")
    jar.copyTo(temp, overwrite = true)
    atomicMoveOrFallback(temp.toPath(), target.toPath())
    return target
  }

  /**
   * Extracts the embedded companion JAR, rewriting its `plugin.yml` to inherit the user's [depend]
   * / [softdepend] declarations. The rewrite matters only for hot-reload, where the user's plugin
   * is staged out of `plugins/` and the companion must claim its depends so Paper orders them
   * before the host loads the plugin. Native modes call this with no arguments: the user's plugin
   * sits in `plugins/` and Paper resolves its depends directly.
   */
  open fun copyCompanion(
      depend: List<String> = emptyList(),
      softdepend: List<String> = emptyList(),
  ) {
    val target = File(pluginsDir, "paperplane-companion.jar")
    val source =
        javaClass.classLoader.getResourceAsStream("paperplane-companion.bin")
            ?: throw IOException(
                "Resource 'paperplane-companion.bin' not found in CLI jar — corrupted build?"
            )
    val sourceBytes = source.use { it.readAllBytes() }
    CompanionJarRewriter.rewriteFromBytes(sourceBytes, target, depend, softdepend)
  }

  /**
   * Extracts the PaperPlane Java agent JAR from CLI resources. Attached to every dev-server JVM
   * (all modes) so the instant tier's in-place class redefinition is available wherever the
   * classifier admits a change.
   */
  fun extractAgent(): File {
    val agentJar = File(serverDir, ".paperplane/paperplane-agent.jar")
    // Always re-extract, exactly like copyCompanion. The agent's contract moves with the CLI (the
    // CRC registry the instant tier verifies against lives in it), and a jar left by an older ppl
    // still satisfies the "agent present" probe — so the tier would advertise itself and then
    // refuse every patch with "no load record" until someone ran `ppl clean`.
    agentJar.parentFile.mkdirs()
    extractResource("paperplane-agent.bin", agentJar)
    return agentJar
  }

  private fun extractResource(resourceName: String, target: File) {
    val stream =
        javaClass.classLoader.getResourceAsStream(resourceName)
            ?: throw IOException("Resource '$resourceName' not found in CLI jar — corrupted build?")
    stream.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
  }

  /**
   * Launches the server with the session-wide [LaunchSpec] — the single source of truth for
   * javaBin, JVM args and agent attachment in every mode and recovery path.
   */
  open fun start(paperJar: File, launch: LaunchSpec) {
    val cmd = mutableListOf(launch.javaBin)
    // Fast startup flags
    cmd.addAll(
        listOf(
            "--enable-native-access=ALL-UNNAMED",
            "-XX:+UseG1GC",
            "-XX:+ParallelRefProcEnabled",
            "-XX:+UnlockExperimentalVMOptions",
            "-XX:+DisableExplicitGC",
            "-XX:InitiatingHeapOccupancyPercent=75",
        )
    )

    if (launch.attachAgent) {
      val agentJar = extractAgent()
      val agentArgs =
          launch.recordedPackages.takeIf { it.isNotEmpty() }?.joinToString(",")?.let { "=$it" }
              ?: ""
      cmd.add("-javaagent:${agentJar.absolutePath}$agentArgs")
    }

    cmd.addAll(launch.jvmArgs)
    cmd.addAll(listOf("-jar", paperJar.absolutePath, "--nogui"))

    // Clear the previous run's discovery/bootstrap leftovers BEFORE the process launches: a stale
    // handshake file would let the dial loop connect to a dead (possibly reassigned) port, and a
    // stale companion-error would abort a perfectly healthy start.
    CompanionSocketFile.delete(serverDir)
    companionErrorFlag(serverDir).delete()

    val pb = ProcessBuilder(cmd).directory(serverDir).redirectErrorStream(true)

    val proc = pb.start()
    process = proc
    processStdin = proc.outputStream
    companion?.close()
    companion = newCompanionClient()
    // Reset only after the fresh process is published, so a concurrent health check never pairs
    // the old dead process with a cleared flag.
    stopRequested = false

    Thread(
            {
              proc.inputStream.bufferedReader().forEachLine { line ->
                if (!logSuppressed) ui.serverLog("  ${formatServerLine(line)}")
              }
            },
            "server-$port-output",
        )
        .apply { isDaemon = true }
        .start()
  }

  open fun stop() {
    // Record the intent BEFORE the early returns: a crashed server that cleanup then stop()s
    // must settle to "not unexpected" too.
    stopRequested = true
    // Drop the companion connection first — the graceful path talks to the server over stdin, and
    // an intentionally-closed connection must never be read as a crash by an in-flight await.
    companion?.close()
    companion = null
    val proc = process ?: return
    if (!proc.isAlive) return
    val unit = java.util.concurrent.TimeUnit.SECONDS

    // Prefer Paper's own "stop" command — it runs the full shutdown sequence on the main thread
    // (disable plugins, save worlds, halt) which is more reliable and quieter than SIGTERM.
    val stdinSent =
        try {
          processStdin?.let {
            it.write("stop\n".toByteArray())
            it.flush()
            true
          } ?: false
        } catch (_: IOException) {
          false
        }

    if (stdinSent && proc.waitFor(GRACEFUL_STOP_TIMEOUT_SECONDS, unit)) {
      process = null
      processStdin = null
      return
    }

    // Graceful path didn't work — fall back to SIGTERM, then SIGKILL.
    proc.destroy()
    if (!proc.waitFor(SIGTERM_TIMEOUT_SECONDS, unit)) {
      proc.destroyForcibly()
      proc.waitFor(FORCE_STOP_TIMEOUT_SECONDS, unit)
    }
    process = null
    processStdin = null
  }

  open fun sendCommand(command: String) {
    processStdin?.let {
      it.write("$command\n".toByteArray())
      it.flush()
    }
  }

  /**
   * Why a [saveWorld] request did not end in a confirmed save. The distinction is load-bearing for
   * callers that sync world files afterwards: only [TimedOut] means a live server was asked to save
   * and may still be writing region files. [Unreachable] means the request never left the CLI, so
   * nothing on the server side was told to save and the on-disk state is whatever the last save
   * left — the same consistency guarantee a dead server gives.
   */
  sealed interface SaveOutcome {
    /** The companion confirmed the flushed save; the world files are on disk. */
    object Saved : SaveOutcome

    /** The companion never confirmed within the timeout. */
    object TimedOut : SaveOutcome

    /** There is no companion connection to ask — it never connected, or the socket dropped. */
    object Unreachable : SaveOutcome
  }

  /**
   * Asks the companion to save the world and waits for its `saveComplete` event. The `saving`
   * status message triggers the save (via Bukkit API, no broadcast) and opens the companion's
   * save-protection window; any stale completion from a previous save is drained first so it can't
   * satisfy this wait.
   */
  open fun saveWorld(timeoutMs: Long = SAVE_TIMEOUT_MS): SaveOutcome {
    val client = companion ?: return SaveOutcome.Unreachable
    client.drainSaveCompletions()
    if (!client.sendStatus(CompanionWire.STATE_SAVING)) return SaveOutcome.Unreachable
    return if (client.awaitSaveComplete(timeoutMs, isAlive = ::isRunning)) SaveOutcome.Saved
    else SaveOutcome.TimedOut
  }

  open fun isRunning(): Boolean = process?.isAlive == true

  /**
   * True only when the server process died WITHOUT [stop] having been requested — a crash, OOM
   * kill, or external termination. Health checks must use this instead of `!isRunning()`: modes
   * restart the server on purpose from watcher callbacks (restart-mode rebuilds, hot-reload leak
   * restarts, post-fix restarts), and sampling `isRunning()` during that stop→start window reads an
   * intentional restart as a server death and tears the whole session down.
   */
  open fun hasExitedUnexpectedly(): Boolean {
    val proc = process ?: return false
    return !proc.isAlive && !stopRequested
  }

  /**
   * How a readiness wait ended. Readiness has two stages — dial the companion socket, then await
   * the explicit `ready` event — and each can fail in several ways that call for different fixes: a
   * companion that refused to enable, a JVM Paper rejected, a server still booting past the
   * deadline. A bare "not ready" collapses them into one indistinguishable answer, so [awaitReady]
   * names the state instead and [description] is written to be read as-is in an error message.
   */
  sealed class ReadinessOutcome(override val description: String) : Readiness {
    override val isReady: Boolean
      get() = this is Ready

    override fun toString(): String = description

    /** The companion reported the server finished startup. */
    object Ready : ReadinessOutcome("the server reported ready")

    /** [awaitReady] was called before [start]; there is no process to wait on. */
    object NotStarted : ReadinessOutcome("no server process has been started")

    /** The companion published a bootstrap failure instead of a socket. */
    class CompanionFailed(val message: String) :
        ReadinessOutcome("the companion failed to enable: $message")

    /** The JVM exited before the companion ever published its socket — see the server log. */
    object DiedWhileDialing :
        ReadinessOutcome("the server process exited before the companion published its socket")

    /** No socket, no bootstrap error, no exit: the companion never enabled at all. */
    object DialTimedOut :
        ReadinessOutcome(
            "the companion never published its socket before the readiness timeout " +
                "(the process was still alive)"
        )

    /** The companion connected, then the JVM died before startup finished. */
    object DiedBeforeReady :
        ReadinessOutcome("the server process exited after the companion connected, before ready")

    /** The companion connected, then its socket dropped while the process kept running. */
    object DisconnectedBeforeReady :
        ReadinessOutcome("the companion connection dropped before the server reported ready")

    /** The companion connected and stayed up, but startup never finished in time. */
    object ReadyTimedOut :
        ReadinessOutcome(
            "the companion connected but never reported ready before the readiness timeout"
        )
  }

  /**
   * Waits for the server to be player-ready: dials the companion socket (discovery via the
   * handshake file), then awaits the companion's explicit `ready` event. The two signals are
   * deliberately separate — an established connection proves the companion enabled, and only the
   * streamed event proves the server finished startup. A companion bootstrap failure (the
   * `companion-error` file) is surfaced and aborts immediately rather than waiting out the timeout.
   *
   * Returns which of the [ReadinessOutcome] states the wait ended in, and renders nothing itself —
   * the caller owns how a readiness failure looks, so the cause is printed once, under whichever
   * headline that call site uses ("Server failed to start", "Standby server failed to start", ...).
   * [timeoutMs] bounds both stages together, as the production timeout always has.
   */
  open fun awaitReady(timeoutMs: Long = SERVER_READY_TIMEOUT_MS): ReadinessOutcome {
    val proc = process ?: return ReadinessOutcome.NotStarted
    // start() creates the client for real runs; the lazy fallback keeps the wait drivable in tests
    // that install a process without going through start().
    val client = companion ?: newCompanionClient().also { companion = it }
    val start = System.currentTimeMillis()
    val dialed =
        client.connect(
            timeoutMs,
            isAlive = { proc.isAlive },
            companionError = { consumeCompanionError() },
        )
    dialFailure(dialed)?.let {
      return it
    }
    val remaining = timeoutMs - (System.currentTimeMillis() - start)
    return when (client.awaitReady(remaining.coerceAtLeast(0), isAlive = { proc.isAlive })) {
      CompanionClient.ReadyOutcome.Ready -> ReadinessOutcome.Ready
      CompanionClient.ReadyOutcome.Died -> ReadinessOutcome.DiedBeforeReady
      CompanionClient.ReadyOutcome.Disconnected -> ReadinessOutcome.DisconnectedBeforeReady
      CompanionClient.ReadyOutcome.TimedOut -> ReadinessOutcome.ReadyTimedOut
    }
  }

  /**
   * Maps a dial that never connected to its outcome. Null when the dial connected and the readiness
   * wait should proceed.
   *
   * The companion's own message is carried out in [ReadinessOutcome.CompanionFailed] rather than
   * printed here: the flag file is deleted by the read, so this is the only copy, and printing it
   * here as well would render it twice once the caller prints the outcome's description.
   */
  private fun dialFailure(outcome: CompanionClient.ConnectOutcome): ReadinessOutcome? =
      when (outcome) {
        is CompanionClient.ConnectOutcome.CompanionFailed ->
            ReadinessOutcome.CompanionFailed(
                outcome.message.ifEmpty { "PaperPlane companion failed to start." }
            )
        CompanionClient.ConnectOutcome.Died -> ReadinessOutcome.DiedWhileDialing
        CompanionClient.ConnectOutcome.TimedOut -> ReadinessOutcome.DialTimedOut
        CompanionClient.ConnectOutcome.Connected -> null
      }

  /**
   * Reads-and-clears the companion's bootstrap failure message, or null when none exists.
   *
   * A read that fails leaves the flag in place and reports "no error yet" so the dial retries on
   * its next poll. Consuming it instead would trade the companion's real cause for the generic
   * fallback and delete the evidence — the same loss the companion's atomic publish exists to
   * prevent, and the reason a transient failure here must not be the last word.
   */
  private fun consumeCompanionError(): String? {
    val errorFile = companionErrorFlag(serverDir)
    if (!errorFile.exists()) return null
    val message = runCatching { errorFile.readText() }.getOrNull() ?: return null
    errorFile.delete()
    return message.trim()
  }

  /**
   * The companion conversation for this server — see [CompanionIpc]. One overridable seam: the
   * delegate reads the live connection through a provider, so it follows every reconnect without
   * being rebuilt.
   */
  internal open val ipc: CompanionIpc = CompanionIpc({ companion }, ::isRunning)
}
