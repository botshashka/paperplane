package dev.paperplane.companion

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * [publishAtomically] is the publish half of every companion→CLI file signal. Its contract is
 * exactly one thing the plain `writeText` it replaced could not offer: a concurrent reader observes
 * the target as absent or complete, never half-written.
 *
 * For `companion-error` a torn read is data loss rather than a hiccup — the CLI's reader consumes
 * destructively — which is why the concurrency case below is a hard requirement, not a nicety.
 */
class AtomicPublishTest {

  @TempDir lateinit var dir: File

  private val message = "PaperPlane companion failed to enable: Unsupported Paper version"

  @Test
  fun `publishes the content to the target`() {
    val target = File(dir, "companion-error")
    publishAtomically(target, message)
    assertEquals(message, target.readText())
  }

  @Test
  fun `creates the parent directory when it does not exist`() {
    // The companion can fail to enable before anything else has created .paperplane/.
    val target = File(dir, "nested/.paperplane/companion-error")
    publishAtomically(target, message)
    assertEquals(message, target.readText())
  }

  @Test
  fun `publishes a relative target without a parent into its absolute parent`() {
    // File("x").parentFile is null; the helper resolves absolutely so the temp can never land in
    // the process working directory by accident.
    val cwd = File(System.getProperty("user.dir"))
    val target = File("atomic-publish-relative-target")
    try {
      publishAtomically(target, message)
      assertEquals(message, File(cwd, target.name).readText())
    } finally {
      File(cwd, target.name).delete()
      File(cwd, "${target.name}.tmp").delete()
    }
  }

  @Test
  fun `replaces an existing target`() {
    val target = File(dir, "companion-error")
    target.writeText("stale message from a previous run")
    publishAtomically(target, message)
    assertEquals(message, target.readText())
  }

  @Test
  fun `replaces a target while a reader holds it open`() {
    // The CLI polls this path with File.readText, so a publish can always land while a reader has
    // the target open. POSIX renames straight over it; Windows needs the retry in moveWithRetry.
    val target = File(dir, "companion-error")
    target.writeText("stale message from a previous run")
    FileInputStream(target).use { publishAtomically(target, message) }
    assertEquals(message, target.readText())
  }

  @Test
  fun `publishes empty content as an empty file`() {
    // The CLI distinguishes "flag absent" from "flag present but blank" — the latter is its
    // fallback path — so an empty publish must produce a file, not skip one.
    val target = File(dir, "companion-error")
    publishAtomically(target, "")
    assertTrue(target.exists(), "an empty publish must still create the flag")
    assertEquals("", target.readText())
  }

  @Test
  fun `overwrites a stale temp sibling left by a killed JVM`() {
    val target = File(dir, "companion-error")
    File(dir, "companion-error.tmp").writeText("half-written junk from a killed process")

    publishAtomically(target, message)

    assertEquals(message, target.readText())
    assertFalse(File(dir, "companion-error.tmp").exists(), "the stale temp must not survive")
  }

  @Test
  fun `leaves no temp sibling behind`() {
    val target = File(dir, "companion-error")
    publishAtomically(target, message)
    assertEquals(
        listOf("companion-error"),
        dir.list()!!.sorted(),
        "the publish must not litter the CLI-visible .paperplane directory",
    )
  }

  @Test
  fun `a failed move propagates and still cleans up the temp sibling`() {
    // A target that cannot be replaced by a rename (a non-empty directory) is the portable way to
    // force the move to fail. The write is best-effort at the call site, but it must not leak.
    val target = File(dir, "companion-error").apply { mkdirs() }
    File(target, "occupant").writeText("x")

    assertThrows(IOException::class.java) { publishAtomically(target, message) }
    assertFalse(
        File(dir, "companion-error.tmp").exists(),
        "a failed publish must not leave its temp sibling behind",
    )
  }

  // ── the rename retry (Windows sharing violations) ────────────────────
  // Not reachable on POSIX, where a rename over an open file always succeeds, so the mover is
  // injected to stand in for the platform.

  @Test
  fun `retries a transient sharing violation and still publishes`() {
    val target = File(dir, "companion-error")
    var attempts = 0
    val flakyMove: (Path, Path) -> Unit = { src, dst ->
      attempts++
      if (attempts < 3) throw AccessDeniedException(dst.toString(), null, "sharing violation")
      Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING)
    }

    publishAtomically(target, message, flakyMove)

    assertEquals(3, attempts, "the publish must retry rather than give up on the first violation")
    assertEquals(message, target.readText())
  }

  @Test
  fun `a sharing violation that never clears propagates`() {
    val target = File(dir, "companion-error")
    var attempts = 0
    val alwaysDenied: (Path, Path) -> Unit = { _, dst ->
      attempts++
      throw AccessDeniedException(dst.toString(), null, "sharing violation")
    }

    assertThrows(AccessDeniedException::class.java) {
      publishAtomically(target, message, alwaysDenied)
    }
    assertTrue(attempts > 1, "a persistent failure must still have been retried, got $attempts")
    assertFalse(File(dir, "companion-error.tmp").exists(), "the temp must not survive the failure")
  }

  @Test
  fun `a concurrent read-and-delete poller never observes a partial file`() {
    // Mirrors PaperServerManager.consumeCompanionError against CompanionPlugin.writeCompanionError:
    // the CLI polls for the flag, reads whatever is there, deletes it, and reports a blank read as
    // the generic "companion failed to start" fallback. Every publish here must survive that.
    //
    // The payload is padded far past a real error message on purpose. A non-atomic write is torn
    // only for as long as it takes to put the bytes down, so a short message leaves a window narrow
    // enough that a stress loop catches it just a fraction of the time. Padding widens the window
    // the implementation has to survive; it does not invent one.
    val rounds = 60
    val payload = (message + "\n").repeat(8_000)
    val target = File(dir, "companion-error")
    val writer = Executors.newSingleThreadExecutor()
    val tornLengths = mutableListOf<Int>()
    var missed = 0

    try {
      for (round in 0 until rounds) {
        val published = writer.submit { publishAtomically(target, payload) }
        val observed = consumeWhenPresent(target, timeoutMs = 10_000)
        published.get(10, TimeUnit.SECONDS)
        target.delete()

        // Only lengths are kept: retaining 60 half-megabyte payloads to answer two questions would
        // hold ~30 MB live for the whole test.
        if (observed == null) {
          // Fail fast — a systematic miss would otherwise burn the full deadline every round.
          missed++
          break
        }
        if (observed != payload) tornLengths += observed.length
      }
    } finally {
      writer.shutdownNow()
    }

    assertTrue(
        tornLengths.isEmpty(),
        "$rounds publishes must all be observed whole; ${tornLengths.size} were torn, " +
            "first was ${tornLengths.firstOrNull()} of ${payload.length} bytes",
    )
    // Guards the guard: if the poller stopped catching publishes, the assert above would pass
    // vacuously and this test would silently stop covering the race.
    assertEquals(0, missed, "the poller must catch every publish")
  }

  /** The CLI's dial loop, minus its sleep: poll until the flag appears, then read-and-delete it. */
  private fun consumeWhenPresent(target: File, timeoutMs: Long): String? {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      if (target.exists()) {
        val text = runCatching { target.readText() }.getOrNull() ?: continue
        target.delete()
        return text
      }
    }
    return null
  }
}
