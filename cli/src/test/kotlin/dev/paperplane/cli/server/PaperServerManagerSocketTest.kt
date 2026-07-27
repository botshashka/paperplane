package dev.paperplane.cli.server

import dev.paperplane.cli.devserver.LoadRequest
import dev.paperplane.cli.devserver.LoadWaitResult
import dev.paperplane.cli.devserver.socketLoadResultWaiter
import dev.paperplane.cli.plugins.atomicMoveOrFallback
import dev.paperplane.cli.testing.FakeCompanionSocket
import dev.paperplane.cli.ui.RecordingTerminal
import dev.paperplane.cli.ui.TerminalUI
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * [PaperServerManager]'s side of the companion socket protocol: the ready wait (dial + explicit
 * `ready` event — never connection-as-readiness), the save round-trip, best-effort sends, and
 * start()'s stale-file hygiene. Split from [PaperServerManagerTest] (config/deploy coverage), which
 * is at the LargeClass ceiling. Driven against a [FakeCompanionSocket] over real TCP.
 */
class PaperServerManagerSocketTest {

  @TempDir lateinit var tempDir: File
  private val terminal = RecordingTerminal()
  private val ui = TerminalUI(terminal)

  private fun createManager(port: Int = 25566, protocolLog: Boolean = false): PaperServerManager {
    val serverDir = File(tempDir, "server-$port")
    val cacheDir = File(tempDir, "cache")
    return PaperServerManager(
        serverDir,
        PaperDownloader(cacheDir),
        ui,
        port = port,
        protocolLog = protocolLog,
    )
  }

  /**
   * [PaperServerManager.awaitReady] reduced to "did it come up", for the setup steps here that only
   * need a live connection before testing something else.
   *
   * Production deliberately has no such helper: every real caller renders the outcome's cause under
   * "Server failed to start", so collapsing it to a Boolean there would throw away the message. In
   * a test the failing outcome is what the assertion prints, so nothing is lost.
   */
  private fun assertReady(manager: PaperServerManager, context: String = "must become ready") {
    assertEquals(PaperServerManager.ReadinessOutcome.Ready, manager.awaitReady(), context)
  }

  // ── protocol-log wiring (dev.protocol-log → live tee) ───────────────

  @Test
  fun `protocolLog true tees the companion protocol to a log file`() {
    val manager = createManager(protocolLog = true)
    manager.serverDir.mkdirs()
    FakeCompanionSocket(manager.serverDir).start().use { companion ->
      withSleeperProcess(manager) {
        Thread {
              companion.awaitConnection()
              companion.sendReady()
            }
            .start()
        assertReady(manager)
      }
    }
    val log = File(manager.serverDir, ".paperplane/protocol-log.ndjson")
    assertTrue(log.exists(), "protocolLog=true must tee the protocol to a log file")
    val text = log.readText()
    assertTrue(
        text.contains("\"dir\":\"send\"") && text.contains("hello"),
        "the teed log must include the sent handshake; got: $text",
    )
    assertTrue(text.contains("\"dir\":\"recv\""), "the teed log must include received lines")
  }

  @Test
  fun `protocolLog false writes no protocol log`() {
    val manager = createManager() // protocolLog defaults to false
    manager.serverDir.mkdirs()
    FakeCompanionSocket(manager.serverDir).start().use { companion ->
      withSleeperProcess(manager) {
        Thread {
              companion.awaitConnection()
              companion.sendReady()
            }
            .start()
        assertReady(manager)
      }
    }
    assertFalse(
        File(manager.serverDir, ".paperplane/protocol-log.ndjson").exists(),
        "protocolLog=false must not create a protocol log",
    )
  }

  // ── Best-effort sends ───────────────────────────────────────────────

  @Test
  fun `sendCompanionStatus is a no-op without a companion connection`() {
    val manager = createManager()
    manager.serverDir.mkdirs()
    // Advisory sends must be droppable: reporting an error while nothing is running cannot throw.
    manager.ipc.sendStatus("error", message = "Build failed")
  }

  @Test
  fun `sendLoadRequest without a connection reports false`() {
    val manager = createManager()
    assertFalse(
        manager.ipc.sendLoadRequest(LoadRequest(requestId = "r1", jarPath = "/x", pluginName = "P"))
    )
  }

  // ── saveWorld ───────────────────────────────────────────────────────

  @Test
  fun `saveWorld reports Unreachable without a companion connection`() {
    val manager = createManager()
    manager.serverDir.mkdirs()
    assertEquals(PaperServerManager.SaveOutcome.Unreachable, manager.saveWorld(timeoutMs = 300))
  }

  @Test
  fun `saveWorld sends the saving status and resolves on the saveComplete event`() {
    val manager = createManager()
    manager.serverDir.mkdirs()
    FakeCompanionSocket(manager.serverDir).start().use { companion ->
      withSleeperProcess(manager) {
        // Establish the connection first: dial + explicit ready event.
        Thread {
              companion.awaitConnection()
              companion.sendReady()
            }
            .start()
        assertReady(manager, "connection + ready event must succeed")

        // Answer the incoming `saving` status with a saveComplete event.
        Thread {
              companion.awaitReceived(2) // hello + status
              companion.sendSaveComplete()
            }
            .start()

        assertEquals(PaperServerManager.SaveOutcome.Saved, manager.saveWorld(timeoutMs = 5_000))
        assertTrue(
            companion.received.any { it.contains("\"state\":\"saving\"") },
            "saveWorld must send the saving status; received: ${companion.received}",
        )
      }
    }
  }

  @Test
  fun `saveWorld times out when the companion never answers`() {
    val manager = createManager()
    manager.serverDir.mkdirs()
    FakeCompanionSocket(manager.serverDir, serverReadyOnWelcome = true).start().use { _ ->
      withSleeperProcess(manager) {
        assertReady(manager, "welcome snapshot alone must satisfy readiness")
        assertEquals(
            PaperServerManager.SaveOutcome.TimedOut,
            manager.saveWorld(timeoutMs = 300),
            "a reachable companion that never confirms must time out, not read as unreachable",
        )
      }
    }
  }

  // ── awaitLoadReport / socketLoadResultWaiter ────────────────────────

  @Test
  fun `awaitLoadReport returns ServerExited without a companion connection`() {
    val manager = createManager()
    manager.serverDir.mkdirs()
    // No connection at all (the server was never started) counts as exited — no report can arrive.
    assertEquals(LoadWaitResult.ServerExited, manager.ipc.awaitLoadReport("r1", 300))
  }

  @Test
  fun `awaitLoadReport resolves the companion's matching report`() {
    val manager = createManager()
    manager.serverDir.mkdirs()
    FakeCompanionSocket(manager.serverDir).start().use { companion ->
      withSleeperProcess(manager) {
        Thread {
              companion.awaitConnection()
              companion.sendReady()
            }
            .start()
        assertReady(manager)

        companion.send("""{"type":"report","requestId":"r1","status":"ok"}""")
        assertInstanceOf(LoadWaitResult.Ok::class.java, manager.ipc.awaitLoadReport("r1", 5_000))
      }
    }
  }

  @Test
  fun `socketLoadResultWaiter delegates to the manager's awaitLoadReport`() {
    val manager = createManager()
    manager.serverDir.mkdirs()
    // The production waiter is a thin delegate: with no connection it yields ServerExited too.
    assertEquals(LoadWaitResult.ServerExited, socketLoadResultWaiter().await(manager, "r1", 300))
  }

  // ── The ready wait ──────────────────────────────────────────────────
  // awaitReady = dial the companion socket + await the explicit `ready` event. The two are
  // deliberately separate signals: a completed connection only proves the companion enabled. These
  // cover the mechanism; the section further down covers which outcome each failure reports.

  @Test
  fun `awaitReady connects to the companion socket and awaits the streamed ready event`() {
    val manager = createManager()
    manager.serverDir.mkdirs()
    FakeCompanionSocket(manager.serverDir).start().use { companion ->
      withSleeperProcess(manager) {
        Thread {
              companion.awaitConnection()
              Thread.sleep(100)
              companion.sendReady()
            }
            .start()

        assertReady(manager)
      }
    }
  }

  @Test
  fun `awaitReady is satisfied by the welcome snapshot when the server was already ready`() {
    // The reconnect case: ServerLoadEvent fired before the CLI connected, so no ready event will
    // ever stream — the welcome's serverReady snapshot must carry the signal.
    val manager = createManager()
    manager.serverDir.mkdirs()
    FakeCompanionSocket(manager.serverDir, serverReadyOnWelcome = true).start().use { _ ->
      withSleeperProcess(manager) { assertReady(manager) }
    }
  }

  @Test
  fun `an established connection alone does not satisfy awaitReady`() {
    // Gate-1 finding: connect-level probes false-pass. Readiness must be the explicit event.
    val manager = createManager()
    manager.serverDir.mkdirs()
    FakeCompanionSocket(manager.serverDir).start().use { companion ->
      withSleeperProcess(manager) {
        val connected = CountDownLatch(1)
        Thread {
              companion.awaitConnection()
              connected.countDown()
            }
            .start()

        val result = AtomicReference<PaperServerManager.ReadinessOutcome>()
        val waiter = Thread { result.set(manager.awaitReady()) }
        waiter.start()

        assertTrue(connected.await(5, TimeUnit.SECONDS))
        // Give the waiter a moment: it must still be blocked despite the live connection.
        waiter.join(500)
        assertTrue(waiter.isAlive, "a connection without a ready event must not unblock the wait")

        companion.sendReady()
        waiter.join(5_000)
        assertEquals(PaperServerManager.ReadinessOutcome.Ready, result.get())
      }
    }
  }

  @Test
  fun `awaitReady carries companion-error out of the dial as CompanionFailed`() {
    val manager = createManager()
    val errorFile = PaperServerManager.companionErrorFlag(manager.serverDir)

    val failed =
        dialUntilErrorPublished(manager, errorFile, "Unsupported Paper version (Paper 1.18)\n")

    // The publish returned before this assert, so the flag was definitely on disk: its absence can
    // only mean the dial consumed it, never that the test failed to produce it.
    assertFalse(errorFile.exists(), "companion-error flag must be consumed (deleted)")
    // The read deletes the file, so the outcome is now the only copy of the companion's own
    // sentence. It has to survive here, because this is where every consumer gets it from: the
    // caller renders it under "Server failed to start" (see the mode render tests) and the E2E
    // asserts on it with no terminal to inspect.
    assertEquals("Unsupported Paper version (Paper 1.18)", failed.message)
    assertTrue(
        failed.description.contains("Unsupported Paper version (Paper 1.18)"),
        "the description is what the caller prints, got: ${failed.description}",
    )
    // The manager itself renders nothing: printing here AND at the call site is how the companion's
    // message ends up on screen twice.
    assertFalse(
        terminal.raw.contains("Unsupported Paper version"),
        "the dial must leave rendering to the caller, got: ${terminal.raw}",
    )
  }

  @Test
  fun `awaitReady falls back to a generic message when companion-error is empty`() {
    val manager = createManager()
    val errorFile = PaperServerManager.companionErrorFlag(manager.serverDir)

    val failed = dialUntilErrorPublished(manager, errorFile, "   ")

    assertFalse(errorFile.exists(), "even a blank flag must be consumed, not left to re-trigger")
    assertEquals(
        "PaperPlane companion failed to start.",
        failed.message,
        "the outcome must carry the fallback too, never an empty message",
    )
  }

  @Test
  fun `awaitReady keeps polling an unreadable companion-error instead of consuming it`() {
    // The last way the real cause could still be lost: if the read fails transiently, consuming the
    // flag anyway would report the generic fallback and delete the evidence. A directory standing
    // in
    // for the flag makes readText fail deterministically on all three platforms.
    val manager = createManager()
    val errorFile = PaperServerManager.companionErrorFlag(manager.serverDir)
    errorFile.mkdirs()
    File(errorFile, "unreadable").writeText("x")

    withSleeperProcess(manager) {
      val result = AtomicReference<PaperServerManager.ReadinessOutcome>()
      val waiter = Thread { result.set(manager.awaitReady()) }
      waiter.start()

      waiter.join(300)
      assertTrue(waiter.isAlive, "an unreadable flag must not end the dial with the fallback")

      // Clear the obstruction and publish for real: the dial must still be there to see it.
      File(errorFile, "unreadable").delete()
      errorFile.delete()
      publishCompanionError(errorFile, "Unsupported Paper version (Paper 1.18)\n")

      waiter.join(10_000)
      assertFalse(waiter.isAlive, "a published companion-error must end the dial promptly")
      val failed =
          assertInstanceOf(
              PaperServerManager.ReadinessOutcome.CompanionFailed::class.java,
              result.get(),
          )
      assertEquals(
          "Unsupported Paper version (Paper 1.18)",
          failed.message,
          "the real cause must survive an earlier unreadable poll",
      )
    }
  }

  /**
   * Drives [PaperServerManager.awaitReady] with no companion socket, publishing [message] as the
   * bootstrap flag once the dial is under way, and asserts the dial ends in
   * [PaperServerManager.ReadinessOutcome.CompanionFailed], which it returns. Leaves the
   * message-specific assertions to the caller.
   *
   * The publish is ordered after the dial has started rather than racing it with a fixed sleep:
   * nothing is listening and no flag exists yet, so the wait cannot have ended on its own. One
   * [CompanionClient] poll interval is 100 ms, so a 200 ms wait covers two full polls.
   */
  private fun dialUntilErrorPublished(
      manager: PaperServerManager,
      errorFile: File,
      message: String,
  ): PaperServerManager.ReadinessOutcome.CompanionFailed {
    val result = AtomicReference<PaperServerManager.ReadinessOutcome>()
    withSleeperProcess(manager) {
      val waiter = Thread { result.set(manager.awaitReady()) }
      waiter.start()

      waiter.join(200)
      assertTrue(waiter.isAlive, "precondition: the dial must still be in progress")

      publishCompanionError(errorFile, message)

      waiter.join(10_000)
      assertFalse(waiter.isAlive, "a published companion-error must end the dial promptly")
    }
    return assertInstanceOf(
        PaperServerManager.ReadinessOutcome.CompanionFailed::class.java,
        result.get(),
        "companion-error must make the readiness wait fail as CompanionFailed",
    )
  }

  // ── awaitReady: naming the failure ──────────────────────────────────
  // "Server failed to start" alone collapses every way readiness can fail into one line, and the
  // run that could tell them apart (a real Paper server in a temp directory) is gone by the time
  // anyone reads it. awaitReady names the state instead, and the modes print its description as the
  // cause — every branch is pinned here, because this is the only place they can be produced on
  // demand.

  @Test
  fun `awaitReady reports NotStarted when there is no process`() {
    assertEquals(PaperServerManager.ReadinessOutcome.NotStarted, createManager().awaitReady(300))
  }

  @Test
  fun `awaitReady reports Ready on the streamed ready event`() {
    val manager = createManager()
    manager.serverDir.mkdirs()
    FakeCompanionSocket(manager.serverDir).start().use { companion ->
      withSleeperProcess(manager) {
        Thread {
              companion.awaitConnection()
              companion.sendReady()
            }
            .start()
        assertEquals(PaperServerManager.ReadinessOutcome.Ready, manager.awaitReady(10_000))
      }
    }
  }

  @Test
  fun `awaitReady reports DialTimedOut when the companion never publishes a socket`() {
    // The live-process, no-socket case: the companion never enabled, and it did not say why.
    val manager = createManager()
    manager.serverDir.mkdirs()
    withSleeperProcess(manager) {
      assertEquals(PaperServerManager.ReadinessOutcome.DialTimedOut, manager.awaitReady(400))
    }
  }

  @Test
  fun `awaitReady reports DiedWhileDialing when the process exits before publishing`() {
    val manager = createManager()
    manager.serverDir.mkdirs()
    startAndAwaitExit(manager)

    assertEquals(PaperServerManager.ReadinessOutcome.DiedWhileDialing, manager.awaitReady())
  }

  @Test
  fun `awaitReady reports ReadyTimedOut when a connected companion never says ready`() {
    // Distinct from DialTimedOut in what it tells you to look at: the companion is up and talking,
    // so the server itself is still booting (or wedged) — not a companion that failed to enable.
    val manager = createManager()
    manager.serverDir.mkdirs()
    FakeCompanionSocket(manager.serverDir).start().use { _ ->
      withSleeperProcess(manager) {
        assertEquals(PaperServerManager.ReadinessOutcome.ReadyTimedOut, manager.awaitReady(1_000))
      }
    }
  }

  @Test
  fun `awaitReady reports DisconnectedBeforeReady when the socket drops mid-wait`() {
    val manager = createManager()
    manager.serverDir.mkdirs()
    FakeCompanionSocket(manager.serverDir).start().use { companion ->
      withSleeperProcess(manager) {
        Thread {
              companion.awaitConnection()
              companion.dropConnection()
            }
            .start()
        // The process outlives the socket here, which is what makes this distinguishable from
        // DiedBeforeReady: the companion died, the JVM did not.
        assertEquals(
            PaperServerManager.ReadinessOutcome.DisconnectedBeforeReady,
            manager.awaitReady(10_000),
        )
      }
    }
  }

  @Test
  fun `awaitReady reports DiedBeforeReady when the process exits after connecting`() {
    val manager = createManager()
    manager.serverDir.mkdirs()
    FakeCompanionSocket(manager.serverDir).start().use { companion ->
      withSleeperProcess(manager) { proc ->
        Thread {
              companion.awaitConnection()
              proc.destroyForcibly()
            }
            .start()
        // A dead process also drops its socket, so this must not report the drop: the exit is the
        // cause and the drop is the symptom.
        assertEquals(
            PaperServerManager.ReadinessOutcome.DiedBeforeReady,
            manager.awaitReady(10_000),
        )
      }
    }
  }

  @Test
  fun `every readiness outcome describes itself`() {
    // The descriptions are what a failed E2E prints, so an empty or duplicated one is a defect in
    // the diagnosis rather than a cosmetic slip.
    val outcomes =
        listOf(
            PaperServerManager.ReadinessOutcome.Ready,
            PaperServerManager.ReadinessOutcome.NotStarted,
            PaperServerManager.ReadinessOutcome.CompanionFailed("boom"),
            PaperServerManager.ReadinessOutcome.DiedWhileDialing,
            PaperServerManager.ReadinessOutcome.DialTimedOut,
            PaperServerManager.ReadinessOutcome.DiedBeforeReady,
            PaperServerManager.ReadinessOutcome.DisconnectedBeforeReady,
            PaperServerManager.ReadinessOutcome.ReadyTimedOut,
        )
    val descriptions = outcomes.map { it.description }
    assertTrue(descriptions.none { it.isBlank() }, "got: $descriptions")
    assertEquals(outcomes.size, descriptions.toSet().size, "outcomes must not share a description")
    // toString is what an assertion message interpolates; an object identity there says nothing.
    assertEquals(descriptions, outcomes.map { it.toString() })
    assertTrue(
        PaperServerManager.ReadinessOutcome.CompanionFailed("boom").description.contains("boom"),
        "the companion's own message must survive into the description",
    )
  }

  @Test
  fun `awaitReady short-circuits when the server process dies before the companion publishes`() {
    val manager = createManager()
    manager.serverDir.mkdirs()
    startAndAwaitExit(manager)

    val start = System.currentTimeMillis()
    assertEquals(PaperServerManager.ReadinessOutcome.DiedWhileDialing, manager.awaitReady())
    assertTrue(
        System.currentTimeMillis() - start < 30_000,
        "a dead process must short-circuit the ready wait",
    )
  }

  // ── start() protocol hygiene ────────────────────────────────────────

  @Test
  fun `start clears a stale handshake file and companion-error before launching`() {
    val manager = createManager()
    manager.serverDir.mkdirs()
    val ppDir = File(manager.serverDir, ".paperplane").apply { mkdirs() }
    val staleSocket =
        File(ppDir, "companion-socket.json").apply {
          writeText("""{"port":1,"token":"stale","protocolVersion":3}""")
        }
    val staleError = File(ppDir, "companion-error").apply { writeText("stale") }

    val javaBin = File(File(System.getProperty("java.home"), "bin"), "java").absolutePath
    manager.start(
        File(tempDir, "missing.jar"),
        LaunchSpec(javaBin, isJbr = false, jvmArgs = emptyList(), attachAgent = false),
    )
    manager.stop()

    assertFalse(staleSocket.exists(), "a stale handshake file could dial a reassigned port")
    assertFalse(staleError.exists(), "a stale companion-error would abort a healthy start")
  }

  /**
   * Starts a server process that exits immediately — java with a nonexistent jar — and returns once
   * it is gone, so the wait under test faces a genuinely dead process rather than a racing one.
   */
  private fun startAndAwaitExit(manager: PaperServerManager) {
    val javaBin = File(File(System.getProperty("java.home"), "bin"), "java").absolutePath
    manager.start(
        File(tempDir, "missing.jar"),
        LaunchSpec(javaBin, isJbr = false, jvmArgs = emptyList(), attachAgent = false),
    )
    val deadline = System.currentTimeMillis() + 30_000
    while (manager.isRunning()) {
      if (System.currentTimeMillis() > deadline) throw AssertionError("process never exited")
      Thread.sleep(50)
    }
  }

  /**
   * Publishes the bootstrap flag atomically (temp sibling + rename), as the companion does. Writing
   * it with `writeText` would reintroduce the exact race these tests exist to pin:
   * `FileOutputStream` truncates before it writes, so the dial's poll can land on an
   * existing-but-empty file, consume it, and report the generic fallback instead of the companion's
   * real cause.
   */
  private fun publishCompanionError(target: File, message: String) {
    target.parentFile.mkdirs()
    val tmp = File(target.parentFile, "${target.name}.tmp")
    tmp.writeText(message)
    atomicMoveOrFallback(tmp.toPath(), target.toPath())
  }

  /**
   * Runs [body] with a genuinely-alive child process installed as the manager's server process (via
   * reflection — start() would spawn a real Paper JVM), handing it that process so a test can kill
   * it mid-wait. Portable: the sleeper is a Java source-launcher one-liner, no POSIX `sleep` binary
   * involved.
   */
  private fun withSleeperProcess(manager: PaperServerManager, body: (Process) -> Unit) {
    val sleeperSrc = File(tempDir, "Sleeper.java")
    if (!sleeperSrc.exists()) {
      sleeperSrc.writeText(
          "public class Sleeper { public static void main(String[] a) throws Exception { Thread.sleep(120_000); } }"
      )
    }
    val javaBin = File(File(System.getProperty("java.home"), "bin"), "java").absolutePath
    val proc = ProcessBuilder(javaBin, sleeperSrc.absolutePath).start()
    val processField = PaperServerManager::class.java.getDeclaredField("process")
    processField.isAccessible = true
    processField.set(manager, proc)
    try {
      body(proc)
    } finally {
      proc.destroyForcibly()
    }
  }
}
