package dev.paperplane.cli.devserver

import dev.paperplane.cli.server.PaperServerManager
import dev.paperplane.cli.server.VelocityManager
import dev.paperplane.cli.testing.DevSessionFixture
import dev.paperplane.cli.testing.FakePaperServerManager
import dev.paperplane.cli.testing.FakeVelocityDownloader
import dev.paperplane.cli.testing.FakeVelocityManager
import java.io.File

/**
 * Shared setup for the [BlueGreenMode] render tests. Those live in two classes: startup, deploy and
 * world-save in [BlueGreenModeRenderTest], and every way a server or proxy can fail to come up in
 * [BlueGreenModeReadinessRenderTest]. Split because one class covering both hit detekt's LargeClass
 * ceiling; the setup is here rather than duplicated so the two can't drift.
 *
 * Lives in the `devserver` package, not `testing`, because [TestableBlueGreenMode] overrides
 * `enterFixRecovery` — a `protected` member of a mode class that is itself package-internal.
 */

/** Test subclass that stubs the fix-recovery loop so tests don't block on the real file watcher. */
internal class TestableBlueGreenMode(
    session: DevSession,
    servers: Map<BlueGreenMode.Slot, PaperServerManager>,
    velocityDownloader: FakeVelocityDownloader,
    velocityManager: FakeVelocityManager,
    var fixRecoveryEntered: Boolean = false,
) :
    BlueGreenMode(
        session = session,
        servers = servers,
        velocityDownloader = velocityDownloader,
        velocityManager = velocityManager,
    ) {
  override fun enterFixRecovery(): DevSession.RunningState? {
    fixRecoveryEntered = true
    return null
  }
}

/** A wired blue-green mode plus the handles a test needs to drive and inspect it. */
internal class BlueGreenSetup(
    val mode: TestableBlueGreenMode,
    val fixture: DevSessionFixture,
    val proxy: FakeVelocityManager,
    val serverA: FakePaperServerManager,
    val serverB: FakePaperServerManager,
) {
  operator fun component1() = mode

  operator fun component2() = fixture

  operator fun component3() = proxy
}

/**
 * Builds a blue-green mode over two fake backends and a fake proxy. Both backends share
 * [readyResult] — a test that needs them to differ (only the standby fails, say) reassigns
 * [BlueGreenSetup.serverA] / [BlueGreenSetup.serverB] after startup has succeeded.
 */
internal fun newBlueGreenMode(
    tempDir: File,
    readyResult: PaperServerManager.ReadinessOutcome = PaperServerManager.ReadinessOutcome.Ready,
    buildResult: Boolean = true,
    proxyReadyResult: VelocityManager.ProxyReadiness = VelocityManager.ProxyReadiness.Ready,
    simulatedServerLogs: List<String> = emptyList(),
    simulatedProxyLogs: List<String> = emptyList(),
): BlueGreenSetup {
  val fixture = DevSessionFixture(tempDir).withMetadata()
  fixture.gradle.nextBuildResult = buildResult
  val serverA =
      FakePaperServerManager(
          File(fixture.ppDir, "server").apply { mkdirs() },
          fixture.downloader,
          fixture.ui,
          readyResult = readyResult,
          simulatedLogs = simulatedServerLogs,
      )
  val serverB =
      FakePaperServerManager(
          File(fixture.ppDir, "server-swap").apply { mkdirs() },
          fixture.downloader,
          fixture.ui,
          readyResult = readyResult,
      )
  val proxy =
      FakeVelocityManager(
          File(fixture.ppDir, "proxy"),
          fixture.ui,
          readyResult = proxyReadyResult,
          simulatedLogs = simulatedProxyLogs,
      )
  val mode =
      TestableBlueGreenMode(
          session = fixture.session,
          servers = mapOf(BlueGreenMode.Slot.SERVER to serverA, BlueGreenMode.Slot.SWAP to serverB),
          velocityDownloader = FakeVelocityDownloader(File(fixture.ppDir, "cache")),
          velocityManager = proxy,
      )
  return BlueGreenSetup(mode, fixture, proxy, serverA, serverB)
}
