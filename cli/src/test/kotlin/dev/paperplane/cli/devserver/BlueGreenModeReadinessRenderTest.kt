package dev.paperplane.cli.devserver

import dev.paperplane.cli.server.PaperServerManager
import dev.paperplane.cli.server.VelocityManager
import dev.paperplane.cli.testing.DevSessionFixture
import dev.paperplane.cli.testing.FakePaperServerManager
import dev.paperplane.cli.testing.FakeVelocityDownloader
import dev.paperplane.cli.testing.FakeVelocityManager
import dev.paperplane.cli.ui.TerminalUI.PhaseEnd
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Every way a [BlueGreenMode] server or proxy can fail to come up, and what the user is told.
 *
 * Blue-green has more of these than the other modes — a proxy, two backends, a swap, and a
 * background pre-warm — and each failure calls for a different fix, so each must name itself rather
 * than share one "failed to start" line. Split from [BlueGreenModeRenderTest] (startup, deploy,
 * world-save), which is at the LargeClass ceiling; shared setup is in `BlueGreenTestSetup.kt`.
 */
class BlueGreenModeReadinessRenderTest {

  @TempDir lateinit var tempDir: File

  private fun newMode(
      readyResult: PaperServerManager.ReadinessOutcome = PaperServerManager.ReadinessOutcome.Ready,
      proxyReadyResult: VelocityManager.ProxyReadiness = VelocityManager.ProxyReadiness.Ready,
  ): BlueGreenSetup =
      newBlueGreenMode(
          tempDir,
          readyResult = readyResult,
          proxyReadyResult = proxyReadyResult,
      )

  // ── Proxy failed to start ──────────────────────────────────────────

  @Test
  fun `proxy failed to start names its cause and bails before paper server`() {
    val (mode, fixture, proxy) = newMode(proxyReadyResult = VelocityManager.ProxyReadiness.Died)

    val outcome = mode.runStartup()

    assertEquals(DevSession.StartupOutcome.Aborted, outcome)
    assertTrue(fixture.terminal.writes.any { it.contains("Proxy failed to start") })
    // A Velocity that crashed on its config and one that is merely slow need different fixes.
    assertTrue(
        fixture.terminal.writes.any {
          it.contains(VelocityManager.ProxyReadiness.Died.description)
        },
        "the proxy failure must name its cause, got: ${fixture.terminal.writes}",
    )
    assertFalse(fixture.terminal.writes.any { it.contains("Watching for changes") })
    assertTrue(proxy.calls.contains("awaitReady"))

    // The proxy path shares the server path's renderer, so it must share its shape too: the cause
    // lines up under the headline text rather than under the ✗, and it is a status — one step
    // failed, so exactly one ✗ says so. A `contains` assertion alone passes either way.
    val headline = fixture.terminal.writes.last { it.contains("Proxy failed to start") }
    val cause =
        fixture.terminal.writes.last {
          it.contains(VelocityManager.ProxyReadiness.Died.description)
        }
    assertEquals(
        headline.indexOf("Proxy failed to start"),
        cause.indexOf(VelocityManager.ProxyReadiness.Died.description),
        "the cause must start in the same column as the headline text\n" +
            "headline: [$headline]\n   cause: [$cause]",
    )
    assertFalse(
        cause.contains("✗"),
        "the cause is a status under the headline, not a second failure: [$cause]",
    )
  }

  // ── Paper server failed to start ───────────────────────────────────

  @Test
  fun `paper server failed to start names its cause after proxy is up`() {
    val (mode, fixture, _) =
        newMode(readyResult = PaperServerManager.ReadinessOutcome.DiedWhileDialing)

    val outcome = mode.runStartup()

    assertEquals(DevSession.StartupOutcome.Aborted, outcome)
    // Proxy did come up successfully.
    assertTrue(fixture.terminal.writes.any { it.contains("Velocity proxy ready") })
    // But the paper server failed — and says which of the two readiness stages it died in, so this
    // is distinguishable from the proxy failure above rather than the same generic line.
    assertTrue(fixture.terminal.writes.any { it.contains("Server failed to start") })
    assertTrue(
        fixture.terminal.writes.any {
          it.contains(PaperServerManager.ReadinessOutcome.DiedWhileDialing.description)
        },
        "the server failure must name its cause, got: ${fixture.terminal.writes}",
    )
    assertFalse(fixture.terminal.writes.any { it.contains("Watching for changes") })
  }

  // ── Standby that never comes ready ─────────────────────────────────

  @Test
  fun `a standby that never comes ready names its cause on the console and to the players`() {
    val fixture = DevSessionFixture(tempDir).withMetadata()
    val serverA =
        FakePaperServerManager(
            File(fixture.ppDir, "server").apply { mkdirs() },
            fixture.downloader,
            fixture.ui,
        )
    val serverB =
        FakePaperServerManager(
            File(fixture.ppDir, "server-swap").apply { mkdirs() },
            fixture.downloader,
            fixture.ui,
        )
    val mode =
        TestableBlueGreenMode(
            session = fixture.session,
            servers =
                mapOf(BlueGreenMode.Slot.SERVER to serverA, BlueGreenMode.Slot.SWAP to serverB),
            velocityDownloader = FakeVelocityDownloader(File(fixture.ppDir, "cache")),
            velocityManager = FakeVelocityManager(File(fixture.ppDir, "proxy"), fixture.ui),
        )
    assertInstanceOf(DevSession.StartupOutcome.Running::class.java, mode.runStartup())
    serverA.sentStatuses.clear()
    // Only the standby fails, and only from here on — startup had to succeed to get a live active.
    serverB.readyResult = PaperServerManager.ReadinessOutcome.ReadyTimedOut
    val paperJar = File(fixture.ppDir, "paper.jar").apply { writeText("fake") }

    val (slot, end) = mode.rebuild(fixture.gradle.nextMetadata!!, paperJar)

    // The swap is abandoned and the active server keeps the players.
    assertEquals(BlueGreenMode.Slot.SERVER, slot)
    assertEquals(PhaseEnd.Waiting, end)
    assertTrue(fixture.terminal.writes.any { it.contains("Standby server failed to start") })
    assertTrue(
        fixture.terminal.writes.any {
          it.contains(PaperServerManager.ReadinessOutcome.ReadyTimedOut.description)
        },
        "the standby failure must name its cause, got: ${fixture.terminal.writes}",
    )
    // The players are on the active server watching a swap that isn't coming — the console line is
    // on the developer's screen, not theirs, so the broadcast carries the cause too.
    val broadcast = serverA.sentStatuses.last { it.first == "error" }.second
    assertNotNull(broadcast, "the active server's players must be told the swap failed")
    assertTrue(
        broadcast!!.contains(PaperServerManager.ReadinessOutcome.ReadyTimedOut.description),
        "the broadcast must carry the cause, got: $broadcast",
    )
    assertTrue(
        serverB.calls.contains("stop"),
        "a standby that never came ready must be stopped; calls were ${serverB.calls}",
    )
  }

  // ── Pre-warm that never comes up ───────────────────────────────────

  @Test
  fun `a failed pre-warm warns that the next swap will start cold`() {
    val fixture = DevSessionFixture(tempDir).withMetadata()
    val serverA =
        FakePaperServerManager(
            File(fixture.ppDir, "server").apply { mkdirs() },
            fixture.downloader,
            fixture.ui,
        )
    val serverB =
        FakePaperServerManager(
            File(fixture.ppDir, "server-swap").apply { mkdirs() },
            fixture.downloader,
            fixture.ui,
        )
    val mode =
        TestableBlueGreenMode(
            session = fixture.session,
            servers =
                mapOf(BlueGreenMode.Slot.SERVER to serverA, BlueGreenMode.Slot.SWAP to serverB),
            velocityDownloader = FakeVelocityDownloader(File(fixture.ppDir, "cache")),
            velocityManager = FakeVelocityManager(File(fixture.ppDir, "proxy"), fixture.ui),
        )
    assertInstanceOf(DevSession.StartupOutcome.Running::class.java, mode.runStartup())
    // The swap itself succeeds; only the pre-warm of the retiring active fails afterwards.
    serverA.runningResult = false
    serverA.readyResult = PaperServerManager.ReadinessOutcome.DialTimedOut
    val paperJar = File(fixture.ppDir, "paper.jar").apply { writeText("fake") }

    val (_, end) = mode.rebuild(fixture.gradle.nextMetadata!!, paperJar)
    mode.awaitPreWarmForTest()

    // The session continues — the active server is fine, so this is a warning, not an error.
    assertEquals(PhaseEnd.Watching, end)
    assertTrue(
        fixture.terminal.writes.any { it.contains("next swap will start cold") },
        "a silently failed pre-warm just looks like a slow swap later, got: " +
            "${fixture.terminal.writes}",
    )
    assertTrue(
        fixture.terminal.writes.any {
          it.contains(PaperServerManager.ReadinessOutcome.DialTimedOut.description)
        },
        "the pre-warm warning must name its cause, got: ${fixture.terminal.writes}",
    )
    assertFalse(
        fixture.terminal.writes.any { it.contains("✗") && it.contains("cold") },
        "a failed pre-warm is not a failed step — the active server is still serving players",
    )
  }

  // ── Fix-recovery proxy restart ─────────────────────────────────────

  @Test
  fun `ensureProxyRunning reports a proxy that never comes back up`() {
    // The recovery path can't abort on this and the caller has no failure channel, but a silent
    // failure here means players reconnect to nothing while the server reports itself ready.
    val (mode, fixture, proxy) = newMode(proxyReadyResult = VelocityManager.ProxyReadiness.TimedOut)
    proxy.runningResult = false

    mode.ensureProxyRunning()

    assertTrue(fixture.terminal.writes.any { it.contains("Proxy failed to start") })
    assertTrue(
        fixture.terminal.writes.any {
          it.contains(VelocityManager.ProxyReadiness.TimedOut.description)
        },
        "the recovery proxy failure must name its cause, got: ${fixture.terminal.writes}",
    )
  }

  @Test
  fun `ensureProxyRunning stays silent when the proxy comes up`() {
    val (mode, fixture, proxy) = newMode()
    proxy.runningResult = false

    mode.ensureProxyRunning()

    assertFalse(fixture.terminal.writes.any { it.contains("Proxy failed to start") })
  }

  @Test
  fun `a recovered server that never comes ready names its cause`() {
    val fixture = DevSessionFixture(tempDir).withMetadata()
    val blue =
        FakePaperServerManager(
            File(fixture.ppDir, "server"),
            fixture.downloader,
            fixture.ui,
            readyResult = PaperServerManager.ReadinessOutcome.DiedBeforeReady,
        )
    val swap =
        FakePaperServerManager(File(fixture.ppDir, "server-swap"), fixture.downloader, fixture.ui)
    val mode =
        TestableBlueGreenMode(
            session = fixture.session,
            servers = mapOf(BlueGreenMode.Slot.SERVER to blue, BlueGreenMode.Slot.SWAP to swap),
            velocityDownloader = FakeVelocityDownloader(File(fixture.ppDir, "cache")),
            velocityManager = FakeVelocityManager(File(fixture.ppDir, "proxy"), fixture.ui),
        )
    val paperJar = File(fixture.ppDir, "paper.jar").apply { writeText("fake") }

    val recovered = mode.startFixedServer(fixture.gradle.nextMetadata!!, paperJar)

    assertNull(recovered, "a server that never came ready is not a running state")
    assertTrue(fixture.terminal.writes.any { it.contains("Server failed to start") })
    assertTrue(
        fixture.terminal.writes.any {
          it.contains(PaperServerManager.ReadinessOutcome.DiedBeforeReady.description)
        },
        "the recovered server's failure must name its cause, got: ${fixture.terminal.writes}",
    )
  }

  @Test
  fun `a pre-warm that throws still says why the next swap will start cold`() {
    val fixture = DevSessionFixture(tempDir).withMetadata()
    val serverA =
        FakePaperServerManager(
            File(fixture.ppDir, "server").apply { mkdirs() },
            fixture.downloader,
            fixture.ui,
        )
    val serverB =
        FakePaperServerManager(
            File(fixture.ppDir, "server-swap").apply { mkdirs() },
            fixture.downloader,
            fixture.ui,
        )
    val mode =
        TestableBlueGreenMode(
            session = fixture.session,
            servers =
                mapOf(BlueGreenMode.Slot.SERVER to serverA, BlueGreenMode.Slot.SWAP to serverB),
            velocityDownloader = FakeVelocityDownloader(File(fixture.ppDir, "cache")),
            velocityManager = FakeVelocityManager(File(fixture.ppDir, "proxy"), fixture.ui),
        )
    assertInstanceOf(DevSession.StartupOutcome.Running::class.java, mode.runStartup())
    // The swap succeeds; the pre-warm of the retiring active throws partway through.
    serverA.runningResult = false
    serverA.startThrows = IllegalStateException("port 25567 is already bound")
    val paperJar = File(fixture.ppDir, "paper.jar").apply { writeText("fake") }

    val (_, end) = mode.rebuild(fixture.gradle.nextMetadata!!, paperJar)
    mode.awaitPreWarmForTest()

    // Swallowing this is what the catch is for; swallowing it *silently* is not.
    assertEquals(PhaseEnd.Watching, end)
    assertTrue(
        fixture.terminal.writes.any { it.contains("port 25567 is already bound") },
        "the thrown cause must reach the user, got: ${fixture.terminal.writes}",
    )
  }
}
