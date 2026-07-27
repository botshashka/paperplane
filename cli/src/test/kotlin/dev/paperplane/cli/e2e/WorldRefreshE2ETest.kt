package dev.paperplane.cli.e2e

import dev.paperplane.cli.Versions
import dev.paperplane.cli.devserver.ServerWorldPaths
import dev.paperplane.cli.devserver.WorldRefreshFlow
import dev.paperplane.cli.server.IncrementalSync
import dev.paperplane.cli.server.LaunchSpec
import dev.paperplane.cli.server.PaperDownloader
import dev.paperplane.cli.server.PaperServerManager
import dev.paperplane.cli.server.WorldSync
import dev.paperplane.cli.ui.RecordingTerminal
import dev.paperplane.cli.ui.TerminalUI
import dev.paperplane.cli.util.JavaRuntimeUtil
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir

/**
 * End-to-end proof of the world-refresh primitives against a REAL Paper server — the flushed save
 * round-trip, the CoW world sync, the warmup hook, and the secondary-world refresh RPC (first load
 * AND reload-with-unload), driven exactly as step 6's Fresh swap sequence will drive them. No dev
 * mode consumes these yet, so this test is their integration record.
 *
 * Gated behind `PPL_E2E=1` (downloads Paper, boots a real JVM, takes ~1–2 minutes):
 * ```
 * PPL_E2E=1 ./gradlew :cli:test --tests "dev.paperplane.cli.e2e.WorldRefreshE2ETest"
 * ```
 *
 * Every run — passing, failing or skipped — leaves its record in `cli/build/e2e/` (uploaded by CI):
 * `trail.log` (how far it got), `logs/latest.log` (Paper's own account), `terminal.log` (the
 * recorded console) and `paperplane/` (the protocol log and companion handshake files). See
 * [E2EEvidence] for why the server directory cannot simply be kept instead.
 *
 * `protocol-log.ndjson` in that directory is also the harvest source for the captured-real replay
 * fixtures (`fixtures/protocol-log-world-refresh.ndjson`).
 */
@EnabledIfEnvironmentVariable(named = "PPL_E2E", matches = "1")
class WorldRefreshE2ETest {

  companion object {
    /**
     * A pinned Paper on the date-based line, matching CI's `PINNED_PAPER_VERSION` so this and the
     * smoke test cannot drift apart. Overridable with `PPL_E2E_PAPER_VERSION` so CI single-sources
     * it alongside the smoke test's `SMOKE_PAPER_VERSION`; point it at a newer build to use this as
     * a world-load drift canary.
     *
     * Note this needs a JDK 25+ on PATH — Paper's 26.x line refuses to start below Java 25.
     */
    private val PAPER_VERSION: String
      get() = System.getenv("PPL_E2E_PAPER_VERSION")?.takeIf { it.isNotBlank() } ?: "26.1.2"

    /**
     * The JVM that hosts the Paper server, which is NOT this test's own JVM: Gradle runs the suite
     * on the repo's Java 21 toolchain, and Paper 26.x refuses to start below 25. Defaults to PATH
     * `java` — what the KDoc above asks CI to provide — and is overridable with `PPL_E2E_JAVA`.
     */
    private val SERVER_JAVA: String
      get() = System.getenv("PPL_E2E_JAVA")?.takeIf { it.isNotBlank() } ?: "java"

    private const val PORT = 25599

    /** The synced secondary world under test, and a second clone of the same source for step 6. */
    private const val DEV_WORLD = "devworld"
    private const val OTHER_DEV_WORLD = "devworld2"
  }

  @TempDir lateinit var tempDir: File

  /**
   * Held as a field, not built inline where the manager is constructed. The companion's bootstrap
   * failure message reaches the CLI through [TerminalUI.error] and nowhere else — the
   * `companion-error` file it came from is read-and-deleted by the dial — so a run that drops its
   * reference to this terminal has thrown away the only account of why the server never came up.
   */
  private val terminal = RecordingTerminal()
  private val ui = TerminalUI(terminal)

  /** Constructed first, so even a failure inside [startRealServer] lands in the trail. */
  private val evidence = E2EEvidence()

  /** Downloads Paper, configures the server dir (eula, companion), and starts the JVM. */
  private fun startRealServer(serverDir: File): PaperServerManager {
    evidence.mark("Paper $PAPER_VERSION, server JVM `$SERVER_JAVA`, port $PORT")
    // A persistent cache so repeated E2E runs don't re-download the Paper jar.
    val cacheDir = File(System.getProperty("java.io.tmpdir"), "ppl-e2e-paper-cache")
    val manager =
        PaperServerManager(serverDir, PaperDownloader(cacheDir), ui, PORT, protocolLog = true)
    val paperJar = manager.downloadServer(PAPER_VERSION)
    evidence.mark("downloaded ${paperJar.name}")
    manager.cleanupStale()
    manager.configure()
    File(serverDir, "eula.txt").writeText("eula=true\n")
    manager.copyCompanion()
    // Skip rather than fail when the host JVM is too old: this job is `continue-on-error` in CI, so
    // a hard failure here is indistinguishable from silence and would quietly cost the only
    // real-Paper coverage of the world-load path. Marked either way — a skip is a run that proved
    // nothing, and the trail is where that stops looking like a pass.
    val hostJava = JavaRuntimeUtil.majorVersion(SERVER_JAVA)
    val required = Versions.minimumJava(PAPER_VERSION)
    evidence.mark(
        "`$SERVER_JAVA` is Java ${hostJava ?: "unavailable"}; Paper $PAPER_VERSION needs $required" +
            if (hostJava != null && hostJava >= required) "" else " — SKIPPING"
    )
    assumeTrue(
        hostJava != null && hostJava >= required,
        "Paper $PAPER_VERSION needs Java $required; `$SERVER_JAVA` is ${hostJava ?: "unavailable"}",
    )
    val launch =
        LaunchSpec(SERVER_JAVA, isJbr = false, jvmArgs = listOf("-Xmx2G"), attachAgent = false)
    manager.start(paperJar, launch)
    evidence.mark("server process started")
    return manager
  }

  /**
   * Waits for readiness and, when it never comes, says which of the readiness states happened and
   * what the server's own last lines were.
   *
   * Asked for by outcome, not by Boolean: a bare `false` collapses a companion that refused to
   * enable, a JVM Paper rejected, and a server still booting past the deadline into one word — and
   * by the time anyone reads the failure, the run that could tell them apart has been deleted along
   * with the temp directory.
   */
  private fun assertServerBecomesReady(manager: PaperServerManager, serverDir: File) {
    val readiness = manager.awaitReady()
    evidence.mark("readiness: $readiness")
    assertEquals(PaperServerManager.ReadinessOutcome.Ready, readiness) {
      "the real server must become ready — full evidence in ${evidence.dir.absolutePath}\n" +
          evidence.serverTail(serverDir, terminal.raw)
    }
  }

  /**
   * Copies this run's diagnostic surface out of the `@TempDir` before it is deleted. Called from a
   * `finally` whatever happened — including the [assumeTrue] skip, where the trail is what stops a
   * run that proved nothing from reading like a pass.
   */
  private fun preserveEvidence(serverDir: File) {
    evidence.mark("server stopped; preserving evidence")
    evidence.preserve(serverDir, terminal.raw)
    // Harvest source for the captured-real replay fixtures. Kept at the top level of the evidence
    // directory, where the fixture-refresh instructions point, and not only inside the
    // `paperplane/` copy of the server's own `.paperplane/`.
    val log = File(serverDir, ".paperplane/protocol-log.ndjson")
    if (log.isFile) {
      val out = File(evidence.dir, "protocol-log.ndjson")
      out.parentFile.mkdirs()
      log.copyTo(out, overwrite = true)
    }
  }

  /**
   * Runs the warmup and waits out its directory deletion. Deletion is eventually-consistent —
   * Paper's async chunk I/O can drop a late file into the directory after the unload, which the
   * companion's retry chain then removes — so poll instead of asserting immediately.
   *
   * [paths] is what makes this assertion real on both Paper lines: the warmup world's directory is
   * a sibling of the level on `≤ 1.21.x` and a dimension directory INSIDE it on 26.x, and a test
   * that watched the wrong one would pass by looking at a path nothing ever creates.
   */
  private fun assertWarmupLeavesNothingBehind(flow: WorldRefreshFlow, paths: ServerWorldPaths) {
    val warmup = flow.warmUp()
    assertInstanceOf(WorldRefreshFlow.WarmupResult.Ok::class.java, warmup, "warmup: $warmup")
    val warmupDir = paths.directoryOf("paperplane_warmup")
    val deleteDeadline = System.currentTimeMillis() + 10_000
    while (warmupDir.exists() && System.currentTimeMillis() < deleteDeadline) {
      Thread.sleep(200)
    }
    assertFalse(
        warmupDir.exists(),
        "the warmup world directory must be deleted; leftover: " +
            warmupDir.walkTopDown().joinToString { it.path },
    )
  }

  /**
   * Syncs a SECOND clone of the same live primary world and refreshes it, asserting the two clones
   * end up with different world UUIDs.
   *
   * Both clones are byte copies of a world that is loaded right now, so both arrive carrying its
   * persisted identity — the collision the companion clears before every load. Left unresolved, `≤
   * 1.21.x` refuses the load outright while 26.x loads it anyway with a duplicate UUID and lets
   * `getWorld(uuid)` alias; "the two clones are distinct" is the one assertion that catches both,
   * and the world UUID is only visible out here because the refresh reports it.
   */
  private fun assertClonesGetDistinctIdentities(
      flow: WorldRefreshFlow,
      sync: WorldSync,
      paths: ServerWorldPaths,
      alreadyLoaded: WorldRefreshFlow.RefreshedWorld,
  ) {
    sync.sync(
        paths.primaryWorldDir,
        paths.directoryOf(OTHER_DEV_WORLD),
        IncrementalSync.SKIP_LOCK_FILES,
    )

    val other = flow.refresh(OTHER_DEV_WORLD)

    val otherOk =
        assertInstanceOf(WorldRefreshFlow.RefreshResult.Ok::class.java, other, "other: $other")
    assertNotEquals(
        alreadyLoaded.uuid ?: fail("the refresh must report a world UUID"),
        otherOk.world.uuid ?: fail("the refresh must report a world UUID"),
        "two clones of the same live world must not come up sharing its identity",
    )
  }

  @Test
  fun `flushed save, CoW sync, warmup, and secondary-world refresh against a real server`() {
    val serverDir = File(tempDir, "server")
    var started: PaperServerManager? = null
    try {
      val manager = startRealServer(serverDir).also { started = it }

      assertServerBecomesReady(manager, serverDir)

      // 1. Flushed save over the socket: saveComplete only after World#save(flush=true) returns.
      assertEquals(
          PaperServerManager.SaveOutcome.Saved,
          manager.saveWorld(),
          "the flushed save must confirm",
      )
      evidence.mark("flushed save confirmed")

      val flow = WorldRefreshFlow(manager.ipc)

      // 2. The server's own answer to "where do world files go" — Paper 26.x moved every Bukkit
      // world inside the primary level as a dimension directory, so a sync that assumed the old
      // <serverDir>/<name> shape would land somewhere this server never reads.
      val paths = flow.worldPaths() ?: fail("the companion must report where world files live")
      evidence.mark("world paths: $paths")

      // 3. CoW sync of the freshly-saved default world into a secondary world directory.
      val devWorldDir = paths.directoryOf(DEV_WORLD)
      val sync = WorldSync()
      sync.sync(paths.primaryWorldDir, devWorldDir, IncrementalSync.SKIP_LOCK_FILES)
      assertTrue(
          devWorldDir.resolve("region").isDirectory,
          "the sync must deliver the world's region data; got: " +
              devWorldDir.list()?.joinToString().orEmpty(),
      )
      evidence.mark("synced $DEV_WORLD")

      // 4. Warmup hook: throwaway world loads, unloads, and leaves no directory behind.
      assertWarmupLeavesNothingBehind(flow, paths)
      evidence.mark("warmup left nothing behind")

      // 5. Secondary-world refresh: first load...
      val first = flow.refresh(DEV_WORLD)
      val firstOk =
          assertInstanceOf(WorldRefreshFlow.RefreshResult.Ok::class.java, first, "first: $first")
      assertEquals(DEV_WORLD, firstOk.world.worldName)

      assertFalse(firstOk.world.reloaded, "the first refresh loads, it does not reload")

      // ...and a repeat refresh, which must unload the previous incarnation and load anew. Without
      // this the second refresh could silently no-op (Bukkit handing back the already-loaded
      // world) and still report Ok.
      val second = flow.refresh(DEV_WORLD)
      val secondOk =
          assertInstanceOf(WorldRefreshFlow.RefreshResult.Ok::class.java, second, "second: $second")
      assertTrue(
          secondOk.world.reloaded,
          "the repeat refresh must have unloaded the previous incarnation before loading",
      )
      evidence.mark("refreshed $DEV_WORLD twice")

      // 6. World identity: a second clone of the same live world must not share the first's UUID.
      assertClonesGetDistinctIdentities(flow, sync, paths, secondOk.world)
      evidence.mark("clones got distinct identities")

      // 7. A refresh whose world was never synced fails with the real cause, not a timeout.
      val missing = flow.refresh("never_synced")
      val failed =
          assertInstanceOf(
              WorldRefreshFlow.RefreshResult.Failed::class.java,
              missing,
              "missing: $missing",
          )
      assertTrue(failed.message.contains("world sync"), "got: ${failed.message}")
      evidence.mark("all assertions passed")
    } finally {
      // Nested, so evidence is collected whatever happened above — a failed assertion, an
      // exception out of startRealServer, the assumeTrue skip, or a stop() that throws on its way
      // out. A harness that only preserves when it notices a failure is no harness at all.
      try {
        started?.stop()
      } finally {
        preserveEvidence(serverDir)
      }
    }
  }
}
