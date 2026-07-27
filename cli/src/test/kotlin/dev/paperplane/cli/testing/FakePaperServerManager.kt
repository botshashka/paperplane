package dev.paperplane.cli.testing

import dev.paperplane.cli.config.ServerConfig
import dev.paperplane.cli.devserver.LoadRequest
import dev.paperplane.cli.server.CompanionIpc
import dev.paperplane.cli.server.LaunchSpec
import dev.paperplane.cli.server.PaperDownloader
import dev.paperplane.cli.server.PaperServerManager
import dev.paperplane.cli.ui.TerminalUI
import java.io.File

/**
 * Test fake [PaperServerManager] that records every invocation and never spawns a real Paper
 * process (or dials a real companion socket). The fake's [start] synchronously emits the configured
 * [simulatedLogs] via [ui]`.serverLog(...)` so dev-server tests can verify how log lines interleave
 * above the pinned footer. [awaitReady] returns [readyResult]; [isRunning] returns [runningResult].
 * Load requests are captured in [sentLoadRequests].
 *
 * [readyResult] is a [PaperServerManager.ReadinessOutcome] and not a Boolean on purpose: the modes
 * render the outcome's `description` as the cause under "Server failed to start", so a fake that
 * could only say "not ready" would make the thing under test untestable. Script the specific
 * outcome and the render tests can assert the user is told which failure this was.
 *
 * Override the public state by reassigning the fields between phases of a multi-step test.
 */
class FakePaperServerManager(
    serverDir: File,
    downloader: PaperDownloader,
    private val ui: TerminalUI,
    var readyResult: PaperServerManager.ReadinessOutcome =
        PaperServerManager.ReadinessOutcome.Ready,
    var runningResult: Boolean = true,
    var simulatedLogs: List<String> = emptyList(),
    var exitedUnexpectedly: Boolean = false,
) : PaperServerManager(serverDir, downloader, ui) {

  /** Ordered log of every method call for assertions. */
  val calls: MutableList<String> = mutableListOf()

  /** Every [LoadRequest] handed to [sendLoadRequest], in order. */
  val sentLoadRequests: MutableList<LoadRequest> = mutableListOf()

  /**
   * Every status broadcast handed to [CompanionIpc.sendStatus], in order, with its message intact.
   * [calls] records only the state, which is enough for "did it report an error" but not for the
   * error-broadcast text — that reaches players in chat during a blue-green swap, so it is a
   * user-facing string in its own right.
   */
  val sentStatuses: MutableList<Pair<String, String?>> = mutableListOf()

  /**
   * Every [LaunchSpec] handed to [start], in order. Tests assert that all entries are the same
   * session-wide spec — the structural "mirror the args" invariant.
   */
  val launchSpecs: MutableList<LaunchSpec> = mutableListOf()

  override fun cleanupStale() {
    calls += "cleanupStale"
  }

  override fun configure(serverConfig: ServerConfig) {
    calls += "configure"
  }

  override fun configureVelocityForwarding(secret: String) {
    calls += "configureVelocityForwarding"
  }

  override fun stagePlugin(jarPath: File): String {
    calls += "stagePlugin(${jarPath.name})"
    return "/fake/staged/${jarPath.name}"
  }

  override fun copyPluginToPluginsDir(jarPath: File) {
    calls += "copyPluginToPluginsDir(${jarPath.name})"
  }

  override fun removeDeployedPlugin(currentJarName: String) {
    calls += "removeDeployedPlugin($currentJarName)"
  }

  override fun copyCompanion(depend: List<String>, softdepend: List<String>) {
    calls += "copyCompanion(depend=${depend.size},softdepend=${softdepend.size})"
  }

  /**
   * When set, [start] throws it instead of "launching". Models the best-effort I/O around a launch
   * (state sync, jar copy, process spawn) blowing up — the branch blue-green's pre-warm catches.
   */
  var startThrows: Exception? = null

  override fun start(paperJar: File, launch: LaunchSpec) {
    calls += "start(${paperJar.name})"
    startThrows?.let { throw it }
    launchSpecs += launch
    // Stream the simulated server output through ui.serverLog so tests can verify the log lines
    // interleave correctly above the pinned footer (the most fragile rendering path).
    for (line in simulatedLogs) ui.serverLog(line)
  }

  override fun stop() {
    calls += "stop"
  }

  override fun isRunning(): Boolean {
    calls += "isRunning"
    return runningResult
  }

  override fun hasExitedUnexpectedly(): Boolean {
    calls += "hasExitedUnexpectedly"
    return exitedUnexpectedly
  }

  override fun awaitReady(timeoutMs: Long): PaperServerManager.ReadinessOutcome {
    calls += "awaitReady"
    return readyResult
  }

  /** Scripted [saveWorld] outcome — see [PaperServerManager.SaveOutcome]. */
  var saveWorldResult: PaperServerManager.SaveOutcome = PaperServerManager.SaveOutcome.Saved

  override fun saveWorld(timeoutMs: Long): PaperServerManager.SaveOutcome {
    calls += "saveWorld"
    return saveWorldResult
  }

  override fun sendCommand(command: String) {
    calls += "sendCommand($command)"
  }

  /** Scripted redefine capability the fake's "server" advertises. */
  internal var capability: dev.paperplane.cli.devserver.instant.RedefineCapability =
      dev.paperplane.cli.devserver.instant.RedefineCapability.BODY_ONLY

  /**
   * Scripted answer for [CompanionIpc.awaitInstantReport]; echoes the awaited requestId when OK,
   * and reports every requested class as applied — what a real companion does when nothing is
   * skipped.
   */
  internal var instantWaitResult: (String) -> dev.paperplane.cli.devserver.InstantWaitResult =
      { id ->
        val requested = sentInstantSwaps.lastOrNull()
        dev.paperplane.cli.devserver.InstantWaitResult.Answered(
            dev.paperplane.cli.devserver.InstantSwapReport(
                requestId = id,
                status = dev.paperplane.cli.devserver.InstantSwapStatus.OK,
                patched = 1,
                appliedClasses = requested?.classes.orEmpty().map { it.fqcn },
            )
        )
      }

  /** Whether [CompanionIpc.sendInstantSwap] reports the request as delivered. */
  internal var sendInstantSwapResult: Boolean = true

  /** Every instant-swap request handed to [CompanionIpc.sendInstantSwap], in order. */
  internal val sentInstantSwaps: MutableList<dev.paperplane.cli.devserver.InstantSwapRequest> =
      mutableListOf()

  /** The fake conversation: records into [calls] and answers from the scripted fields above. */
  override val ipc: CompanionIpc =
      object : CompanionIpc({ null }, { false }) {
        override fun sendStatus(state: String, duration: String?, message: String?) {
          calls += "sendCompanionStatus($state)"
          sentStatuses += state to message
        }

        override fun sendLoadRequest(request: LoadRequest): Boolean {
          calls += "sendLoadRequest(${request.pluginName})"
          sentLoadRequests += request
          return true
        }

        override fun redefineCapability(): dev.paperplane.cli.devserver.instant.RedefineCapability {
          calls += "redefineCapability"
          return capability
        }

        override fun sendInstantSwap(
            request: dev.paperplane.cli.devserver.InstantSwapRequest
        ): Boolean {
          calls += "sendInstantSwap(${request.pluginName})"
          sentInstantSwaps += request
          return sendInstantSwapResult
        }

        override fun awaitInstantReport(
            expectedRequestId: String,
            timeoutMs: Long,
        ): dev.paperplane.cli.devserver.InstantWaitResult {
          calls += "awaitInstantReport"
          return instantWaitResult(expectedRequestId)
        }
      }
}
