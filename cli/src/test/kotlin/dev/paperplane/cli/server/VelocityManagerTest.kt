package dev.paperplane.cli.server

import dev.paperplane.cli.ui.RecordingTerminal
import dev.paperplane.cli.ui.TerminalUI
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class VelocityManagerTest {

  @TempDir lateinit var tempDir: File
  private val ui = TerminalUI(RecordingTerminal())

  @Test
  fun `configure creates velocity toml with both backends`() {
    val manager = VelocityManager(tempDir, ui)
    manager.configure(serverPort = 25566, swapPort = 25567, proxyPort = 25565)

    val toml = File(tempDir, "velocity.toml").readText()
    assertTrue(toml.contains("server = \"127.0.0.1:25566\""))
    assertTrue(toml.contains("swap = \"127.0.0.1:25567\""))
    assertTrue(toml.contains("bind = \"0.0.0.0:25565\""))
    assertTrue(toml.contains("try = [\"server\", \"swap\"]"))
    assertTrue(toml.contains("player-info-forwarding-mode = \"modern\""))
  }

  @Test
  fun `configure always overwrites velocity toml`() {
    val manager = VelocityManager(tempDir, ui)
    File(tempDir, "velocity.toml").apply {
      parentFile.mkdirs()
      writeText("old-config")
    }

    manager.configure(serverPort = 25566, swapPort = 25567, proxyPort = 25565)

    val toml = File(tempDir, "velocity.toml").readText()
    assertFalse(toml.contains("old-config"))
    assertTrue(toml.contains("[servers]"))
  }

  @Test
  fun `configure writes forwarding secret`() {
    val manager = VelocityManager(tempDir, ui)
    manager.configure(serverPort = 25566, swapPort = 25567, proxyPort = 25565)

    val secret = File(tempDir, "forwarding.secret").readText()
    assertEquals(manager.forwardingSecret, secret)
    assertTrue(secret.matches(Regex("[0-9a-f-]+")), "Should be a UUID")
  }

  @Test
  fun `configure writes initial active server json`() {
    val manager = VelocityManager(tempDir, ui)
    manager.configure(serverPort = 25566, swapPort = 25567, proxyPort = 25565)

    val json = File(tempDir, "active-server.json").readText()
    // Must name a registered backend — the transfer plugin ignores unknown names.
    assertTrue(json.contains("\"active\":\"server\""))
    assertTrue(json.contains("\"transfer\":false"))
  }

  @Test
  fun `writeActiveServer writes transfer signal`() {
    val manager = VelocityManager(tempDir, ui)
    tempDir.mkdirs()

    manager.writeActiveServer("green", transfer = true)

    val json = File(tempDir, "active-server.json").readText()
    assertTrue(json.contains("\"active\":\"green\""))
    assertTrue(json.contains("\"transfer\":true"))
  }

  @Test
  fun `writeActiveServer can clear transfer flag`() {
    val manager = VelocityManager(tempDir, ui)
    tempDir.mkdirs()

    manager.writeActiveServer("green", transfer = true)
    manager.writeActiveServer("green", transfer = false)

    val json = File(tempDir, "active-server.json").readText()
    assertTrue(json.contains("\"transfer\":false"))
  }

  @Test
  fun `clearTransferComplete deletes confirmation file`() {
    val manager = VelocityManager(tempDir, ui)
    tempDir.mkdirs()
    val file = File(tempDir, "transfer-complete")
    file.writeText("12345")
    assertTrue(file.exists())

    manager.clearTransferComplete()

    assertFalse(file.exists())
  }

  @Test
  fun `clearTransferComplete is safe when file missing`() {
    val manager = VelocityManager(tempDir, ui)
    tempDir.mkdirs()
    // Should not throw
    manager.clearTransferComplete()
  }

  @Test
  fun `waitForTransferComplete returns true when file appears`() {
    val manager = VelocityManager(tempDir, ui)
    tempDir.mkdirs()

    // Write the file from a background thread after a short delay
    Thread {
          Thread.sleep(100)
          File(tempDir, "transfer-complete").writeText(System.currentTimeMillis().toString())
        }
        .start()

    val result = manager.waitForTransferComplete(timeoutMs = 3000)
    assertTrue(result)
    // File should be cleaned up
    assertFalse(File(tempDir, "transfer-complete").exists())
  }

  @Test
  fun `waitForTransferComplete returns false on timeout`() {
    val manager = VelocityManager(tempDir, ui)
    tempDir.mkdirs()

    val start = System.currentTimeMillis()
    val result = manager.waitForTransferComplete(timeoutMs = 300)
    val elapsed = System.currentTimeMillis() - start

    assertFalse(result)
    assertTrue(elapsed >= 250, "Should have waited close to timeout, waited ${elapsed}ms")
  }

  @Test
  fun `isRunning returns false when not started`() {
    val manager = VelocityManager(tempDir, ui)
    assertFalse(manager.isRunning())
  }

  @Test
  fun `stop is safe when not started`() {
    val manager = VelocityManager(tempDir, ui)
    manager.stop()
  }

  // ── awaitReady ─────────────────────────────────────────────────────
  // "Proxy failed to start" alone can't tell a Velocity that crashed on its config from one that is
  // merely slow, and by the time the user reads it the proxy is gone. Every branch is pinned here.

  @Test
  fun `awaitReady reports NotStarted when there is no process`() {
    assertEquals(
        VelocityManager.ProxyReadiness.NotStarted,
        VelocityManager(tempDir, ui).awaitReady(port = 1, timeoutMs = 300),
    )
  }

  @Test
  fun `awaitReady reports Ready once something accepts on the port`() {
    val manager = VelocityManager(tempDir, ui)
    java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { listener ->
      withSleeperProcess(manager) {
        assertEquals(
            VelocityManager.ProxyReadiness.Ready,
            manager.awaitReady(port = listener.localPort, timeoutMs = 5_000),
        )
      }
    }
  }

  @Test
  fun `awaitReady reports Died when the proxy exits before binding its port`() {
    val manager = VelocityManager(tempDir, ui)
    // A Velocity that rejects its own velocity.toml exits during startup and never binds. Reported
    // as a timeout it would read as "slow, try again"; the fix is in the proxy log above.
    withExitedProcess(manager) {
      assertEquals(
          VelocityManager.ProxyReadiness.Died,
          manager.awaitReady(port = closedPort(), timeoutMs = 5_000),
      )
    }
  }

  @Test
  fun `awaitReady reports TimedOut when a live proxy never binds its port`() {
    val manager = VelocityManager(tempDir, ui)
    withSleeperProcess(manager) {
      assertEquals(
          VelocityManager.ProxyReadiness.TimedOut,
          manager.awaitReady(port = closedPort(), timeoutMs = 300),
      )
    }
  }

  @Test
  fun `every ProxyReadiness carries a distinct non-blank description`() {
    // The descriptions are the user-visible half of the type: two states sharing one sentence is
    // the failure this exists to prevent, and it would otherwise only show up in a real run.
    val all =
        listOf(
            VelocityManager.ProxyReadiness.Ready,
            VelocityManager.ProxyReadiness.NotStarted,
            VelocityManager.ProxyReadiness.Died,
            VelocityManager.ProxyReadiness.TimedOut,
        )
    val descriptions = all.map { it.description }
    assertTrue(descriptions.none { it.isBlank() }, "got: $descriptions")
    assertEquals(all.size, descriptions.toSet().size, "states must not share a description")
    // toString is what an assertion message interpolates; an object identity there says nothing.
    assertEquals(descriptions, all.map { it.toString() })
  }

  /** A loopback port with nothing on it: bound to claim it, then released. */
  private fun closedPort(): Int =
      java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }

  /**
   * Installs a real, long-lived child process as the manager's, so the readiness poll sees a live
   * proxy without launching Velocity. Mirrors `PaperServerManagerSocketTest.withSleeperProcess` —
   * an actual [Process] is the point, since `isAlive` is what the loop branches on.
   */
  private fun withSleeperProcess(manager: VelocityManager, body: () -> Unit) {
    val src = File(tempDir, "Sleeper.java")
    if (!src.exists()) {
      src.writeText(
          "public class Sleeper { public static void main(String[] a) throws Exception { Thread.sleep(120_000); } }"
      )
    }
    val javaBin = File(File(System.getProperty("java.home"), "bin"), "java").absolutePath
    val proc = ProcessBuilder(javaBin, src.absolutePath).start()
    installProcess(manager, proc)
    try {
      body()
    } finally {
      proc.destroyForcibly()
    }
  }

  /** As [withSleeperProcess], but the process has already exited before the wait begins. */
  private fun withExitedProcess(manager: VelocityManager, body: () -> Unit) {
    val src = File(tempDir, "Exiter.java")
    if (!src.exists()) {
      src.writeText("public class Exiter { public static void main(String[] a) { } }")
    }
    val javaBin = File(File(System.getProperty("java.home"), "bin"), "java").absolutePath
    val proc = ProcessBuilder(javaBin, src.absolutePath).start()
    proc.waitFor()
    installProcess(manager, proc)
    body()
  }

  private fun installProcess(manager: VelocityManager, proc: Process) {
    val field = VelocityManager::class.java.getDeclaredField("process")
    field.isAccessible = true
    field.set(manager, proc)
  }
}
