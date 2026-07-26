package dev.paperplane.companion

import dev.paperplane.companion.host.InnerPluginHost
import dev.paperplane.companion.host.ReflectionProbe
import java.io.File
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.server.ServerLoadEvent
import org.bukkit.plugin.java.JavaPlugin

class CompanionPlugin : JavaPlugin() {
  private companion object {
    /** Mirror of the CLI's `PaperServerManager.companionErrorFlag`; no shared module to hold it. */
    private const val ERROR_FILE_NAME = "companion-error"
  }

  private lateinit var errorCatcher: ErrorCatcher
  private lateinit var messageHandler: CompanionMessageHandler
  private var socketServer: CompanionSocketServer? = null

  override fun onEnable() {
    try {
      errorCatcher = ErrorCatcher(this)
      val socket = buildSocketServer()
      // The host is built lazily on the first load request (hot-reload only). Probing Paper
      // internals here would fail-fast the whole companion on Paper versions that predate the
      // plugin-loader API — but restart/blue-green legitimately run on those and only need the
      // status broadcasts / save protection / auto-op. The probe happens inside this provider the
      // first time a load request arrives; the handler reports a probe failure as a failed report.
      // The leak-diagnostics mode rides in on the load request itself.
      messageHandler =
          CompanionMessageHandler(
              this,
              hostProvider = { leakDiagnostics ->
                val probe = ReflectionProbe.probe(server)
                InnerPluginHost(
                    server,
                    javaClass.classLoader,
                    probe,
                    logger,
                    hostPlugin = this,
                    leakDiagnostics = leakDiagnostics,
                )
              },
              ipc = socket,
          )
      socketServer = socket
      socket.start(serverRoot())

      server.pluginManager.registerEvents(errorCatcher, this)
      server.pluginManager.registerEvents(AutoOpListener(serverRoot()), this)
      server.pluginManager.registerEvents(SaveProtectionListener(messageHandler), this)

      // Signal the CLI that the server is ready AFTER full initialization (worlds, protocol,
      // datapacks). ServerLoadEvent fires after all plugins are loaded AND the server is fully
      // started — marking ready in onEnable() would be too early (protocol handlers aren't up).
      // The readiness signal is an explicit streamed event, never inferred from the connection:
      // an established connection only proves this companion enabled.
      server.pluginManager.registerEvents(
          object : Listener {
            @EventHandler
            fun onServerLoad(@Suppress("UNUSED_PARAMETER") event: ServerLoadEvent) {
              socketServer?.markServerReady()
            }
          },
          this,
      )

      logger.info("PaperPlane companion enabled")
    } catch (
        @Suppress("TooGenericExceptionCaught") // Startup involves reflection, I/O, and server API
        e: Exception) {
      logger.severe("PaperPlane companion failed to enable: ${e.message}")
      logger.severe(e.stackTraceToString())
      writeCompanionError("PaperPlane companion failed to enable: ${e.message}")
      server.pluginManager.disablePlugin(this)
    }
  }

  /**
   * The socket endpoint with every message hopped onto the server main thread before it reaches the
   * handler, whose state is main-thread-confined (same discipline the old scheduler-poll loop
   * enforced). The callbacks close over [messageHandler], assigned after this returns — safe
   * because nothing can connect until start() runs, which happens after the assignment.
   */
  private fun buildSocketServer(): CompanionSocketServer =
      CompanionSocketServer(
          logger,
          onStatus = onMainThread { messageHandler.handleStatus(it) },
          onLoadRequest = onMainThread { messageHandler.handleLoadRequest(it) },
          onInstantSwap = onMainThread { messageHandler.handleInstantSwap(it) },
          onWorldRefresh = onMainThread { messageHandler.handleWorldRefresh(it) },
          onWorldWarmup = onMainThread { messageHandler.handleWorldWarmup(it) },
          // Read here, on the main thread during enable, rather than lazily when a client
          // handshakes: that happens on the accept thread, and the world list is not its to touch.
          // Worlds are loaded before plugins enable, so this is the earliest correct moment.
          worldPaths = detectWorldPaths(),
      )

  /**
   * The world directories the welcome advertises, or null when they can't be read. Never fatal:
   * this runs inside enable, where a throw would disable the companion and take the whole dev loop
   * with it — and everything the companion does apart from placing world files works without it.
   */
  private fun detectWorldPaths(): WorldPaths? =
      try {
        WorldPaths.detect(server)
      } catch (
          @Suppress("TooGenericExceptionCaught") // Any server-API throw must degrade, not disable.
          e: Exception) {
        logger.warning("PaperPlane could not resolve this server's world directories: ${e.message}")
        null
      }

  /** Wraps [handle] so it runs on the server main thread via the scheduler. */
  private fun <T> onMainThread(handle: (T) -> Unit): (T) -> Unit = { value ->
    server.scheduler.runTask(this, Runnable { handle(value) })
  }

  /**
   * Resolves the Paper server root directory. Bukkit's [dataFolder] is
   * `<serverRoot>/plugins/<plugin-name>`, so the root is two levels up.
   */
  private fun serverRoot(): File = dataFolder.absoluteFile.parentFile.parentFile

  /**
   * Writes a companion startup failure to `.paperplane/companion-error` so the CLI's dial loop can
   * report it and abort promptly. This is the one companion→CLI signal that stays a file: a
   * companion that failed to enable may never have constructed (or may be about to tear down) the
   * socket the message would otherwise travel over. Best-effort — a failed write just falls back to
   * the CLI's connect timeout. Published via [publishAtomically]: a torn read here is
   * unrecoverable, because the CLI's reader consumes destructively.
   */
  private fun writeCompanionError(message: String) {
    try {
      publishAtomically(File(serverRoot(), ".paperplane/$ERROR_FILE_NAME"), message)
    } catch (
        @Suppress("TooGenericExceptionCaught") // Diagnostic write must never mask the real failure.
        e: Exception) {
      logger.warning("Failed to write companion-error flag: ${e.message}")
    }
  }

  override fun onDisable() {
    // Tear down the inner plugin BEFORE companion's own teardown — otherwise the inner's
    // onDisable never fires and players' state isn't saved on `stop`. The host is only present if a
    // load request ever built it (hot-reload mode); native modes never created one.
    if (::messageHandler.isInitialized) {
      messageHandler.hostOrNull?.let { host ->
        try {
          host.shutdown()
        } catch (
            @Suppress(
                "TooGenericExceptionCaught"
            ) // Defensive — inner teardown shouldn't take companion down
            e: Exception) {
          logger.warning("Inner plugin shutdown raised: ${e.message}")
        }
      }
    }
    // Close the socket last so the CLI keeps its liveness signal until teardown completes; the
    // close also removes the handshake file so nothing can dial a dead port.
    try {
      socketServer?.close()
    } catch (
        @Suppress("TooGenericExceptionCaught") // Defensive — plugin may be partially initialized
        _: Exception) {}
    socketServer = null
    logger.info("PaperPlane companion disabled")
  }
}
