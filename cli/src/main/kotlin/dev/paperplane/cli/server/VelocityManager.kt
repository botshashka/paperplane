package dev.paperplane.cli.server

import dev.paperplane.cli.ui.Ansi
import dev.paperplane.cli.ui.TerminalUI
import java.io.File
import java.util.UUID

open class VelocityManager(private val proxyDir: File, private val ui: TerminalUI) {
  companion object {
    private const val TRANSFER_POLL_INTERVAL_MS = 100L
    private const val STOP_TIMEOUT_SECONDS = 5L
    private const val FORCE_STOP_TIMEOUT_SECONDS = 2L
    private const val READY_TIMEOUT_MS = 30_000L
    private const val READY_POLL_INTERVAL_MS = 500L
  }

  private var process: Process? = null
  private var proxyPort: Int? = null
  private val pluginsDir = File(proxyDir, "plugins")

  val forwardingSecret: String = UUID.randomUUID().toString()

  open fun configure(serverPort: Int, swapPort: Int, proxyPort: Int) {
    this.proxyPort = proxyPort
    proxyDir.mkdirs()
    pluginsDir.mkdirs()

    // Always overwrite — generated config, needs both backends registered
    File(proxyDir, "velocity.toml")
        .writeText(
            """
            # PaperPlane Velocity proxy config
            bind = "0.0.0.0:$proxyPort"
            motd = "PaperPlane Dev Server"
            show-max-players = 2
            online-mode = false
            player-info-forwarding-mode = "modern"
            announce-forge = false

            [servers]
            server = "127.0.0.1:$serverPort"
            swap = "127.0.0.1:$swapPort"
            try = ["server", "swap"]

            [forced-hosts]

            [advanced]
            compression-threshold = 256
            compression-level = -1
            login-ratelimit = 0
            connection-timeout = 5000
            read-timeout = 30000
            haproxy-protocol = false
            tcp-fast-open = false
            bungee-plugin-message-channel = true
            show-ping-requests = false
            # The instant tier patches only the ACTIVE backend, so the standby runs however many
            # patches behind until the next full swap. Velocity's own failover would walk `try` and
            # silently land players on that stale backend when the active dies — the exact
            # silent-staleness this tier exists to prevent. Routing goes through ReconnectPlugin's
            # explicit activeServer choice instead, and a dev-server crash stays visible.
            failover-on-unexpected-server-disconnect = false

            [query]
            enabled = false
            port = 25577
        """
                .trimIndent() + "\n"
        )

    // Write forwarding secret
    File(proxyDir, "forwarding.secret").writeText(forwardingSecret)

    // Write initial active server state — must name a registered backend ("server"/"swap"); the
    // transfer plugin ignores unknown names and would silently keep its own default.
    writeActiveServer("server")

    // Copy embedded transfer plugin
    copyTransferPlugin()
  }

  open fun clearTransferComplete() {
    File(proxyDir, "transfer-complete").delete()
  }

  open fun waitForTransferComplete(timeoutMs: Long = 5000): Boolean {
    val file = File(proxyDir, "transfer-complete")
    val start = System.currentTimeMillis()
    while (System.currentTimeMillis() - start < timeoutMs) {
      if (file.exists()) {
        file.delete()
        return true
      }
      Thread.sleep(TRANSFER_POLL_INTERVAL_MS)
    }
    return false
  }

  open fun writeActiveServer(serverName: String, transfer: Boolean = false) {
    File(proxyDir, "active-server.json")
        .writeText("""{"active":"$serverName","transfer":$transfer}""")
  }

  open fun start(velocityJar: File, javaBin: String = "java") {
    // Same port ownership as the Paper backends' cleanupStale: a leftover process squatting the
    // proxy port would make Velocity's bind fail while the port-poll in awaitReady happily
    // reaches the squatter and reports a proxy that isn't there.
    proxyPort?.let { killProcessOnPort(it) }
    val cmd =
        listOf(
            javaBin,
            "-Xmx256M",
            "-XX:+UseG1GC",
            "--enable-native-access=ALL-UNNAMED",
            "--add-opens",
            "java.base/java.lang=ALL-UNNAMED",
            "--add-opens",
            "java.base/sun.misc=ALL-UNNAMED",
            "--add-opens",
            "java.base/java.io=ALL-UNNAMED",
            "-jar",
            velocityJar.absolutePath,
        )

    val pb = ProcessBuilder(cmd).directory(proxyDir).redirectErrorStream(true)

    val proc = pb.start()
    process = proc

    Thread(
            {
              proc.inputStream.bufferedReader().forEachLine { line ->
                ui.serverLog("  ${formatProxyLine(line)}")
              }
            },
            "proxy-output",
        )
        .apply { isDaemon = true }
        .start()
  }

  open fun stop() {
    val proc = process ?: return
    if (!proc.isAlive) return

    proc.destroy()
    val exited = proc.waitFor(STOP_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
    if (!exited) {
      proc.destroyForcibly()
      proc.waitFor(FORCE_STOP_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
    }
    process = null
  }

  open fun isRunning(): Boolean = process?.isAlive == true

  /**
   * How a proxy readiness wait ended. The proxy has no companion — readiness is a port poll — so
   * there are fewer states than [PaperServerManager.ReadinessOutcome], but the same reason to name
   * them: "Proxy failed to start" alone leaves the user unable to tell a Velocity that crashed on
   * its config from one that is merely slow. [description] is written to be read as-is.
   */
  sealed class ProxyReadiness(override val description: String) : Readiness {
    override val isReady: Boolean
      get() = this is Ready

    override fun toString(): String = description

    /** The proxy accepted a connection on its port. */
    object Ready : ProxyReadiness("the proxy is accepting connections")

    /** [awaitReady] was called before [start]; there is no process to wait on. */
    object NotStarted : ProxyReadiness("no proxy process has been started")

    /** The JVM exited before the port ever opened — see the proxy log above. */
    object Died : ProxyReadiness("the Velocity process exited before it bound its port")

    /** The process stayed up but never opened the port. */
    object TimedOut :
        ProxyReadiness("the Velocity process never bound its port before the readiness timeout")
  }

  /**
   * Waits up to [timeoutMs] for the proxy to accept connections on [port], polling until it does or
   * the process exits. Renders nothing — the caller owns how the failure looks, the same division
   * as [PaperServerManager.awaitReady]. [timeoutMs] is a parameter only so the timeout branch is
   * reachable in a test without waiting out the production budget; production always uses the
   * default.
   */
  open fun awaitReady(
      port: Int = PaperServerManager.DEFAULT_PORT,
      timeoutMs: Long = READY_TIMEOUT_MS,
  ): ProxyReadiness {
    val proc = process ?: return ProxyReadiness.NotStarted
    val startTime = System.currentTimeMillis()
    while (proc.isAlive && System.currentTimeMillis() - startTime < timeoutMs) {
      try {
        java.net.Socket(java.net.InetAddress.getLoopbackAddress(), port).close()
        return ProxyReadiness.Ready
      } catch (_: Exception) {
        Thread.sleep(READY_POLL_INTERVAL_MS)
      }
    }
    return if (proc.isAlive) ProxyReadiness.TimedOut else ProxyReadiness.Died
  }

  private fun copyTransferPlugin() {
    val stream = javaClass.classLoader.getResourceAsStream("paperplane-velocity.bin")
    if (stream != null) {
      val target = File(pluginsDir, "paperplane-transfer.jar")
      stream.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
    }
  }

  private val proxyLineRegex = Regex("""\[[\d:]+] \[([^]]+)] (.+)""")

  internal fun formatProxyLine(line: String): String {
    val match = proxyLineRegex.find(line)
    val prefix = if (match != null) "proxy/${match.destructured.component1()}" else "proxy"
    val message = if (match != null) match.destructured.component2() else line
    return if (Ansi.useColor) "\u001b[2m[$prefix]\u001b[0m $message" else "[$prefix] $message"
  }
}
