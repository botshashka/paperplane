package dev.paperplane.cli.e2e

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * [E2EEvidence] is the harness that only ever runs when something else has already gone wrong, so
 * it is the one piece of the real-Paper E2E that must be proven without booting Paper: a collector
 * that throws, or that silently preserves nothing, turns a diagnosable failure back into a mystery.
 *
 * These tests drive it against a hand-built server directory — no `PPL_E2E` gate, so they run in
 * every ordinary CI job.
 */
class E2EEvidenceTest {

  @TempDir lateinit var tempDir: File

  private val out: File
    get() = File(tempDir, "evidence")

  private fun serverDir(): File = File(tempDir, "server").apply { mkdirs() }

  private fun File.child(path: String, text: String): File =
      File(this, path).apply {
        parentFile.mkdirs()
        writeText(text)
      }

  // ── The trail ───────────────────────────────────────────────────────

  @Test
  fun `mark writes each stage through immediately, in order`() {
    val evidence = E2EEvidence(out)
    evidence.mark("first")
    // Read before the run ends: a trail only flushed at the end is worthless to a killed JVM.
    val afterFirst = File(out, "trail.log").readText()
    evidence.mark("second")

    assertTrue(afterFirst.contains("first"), "the stage must be on disk immediately: $afterFirst")
    assertFalse(afterFirst.contains("second"))
    val trail = File(out, "trail.log").readText()
    assertTrue(
        trail.indexOf("first") < trail.indexOf("second"),
        "stages must append in order; got: $trail",
    )
    assertTrue(Regex("""\[\s*\d+\.\d{3}s] first""").containsMatchIn(trail), "got: $trail")
  }

  @Test
  fun `the previous run's evidence is cleared, not left to be mistaken for this one's`() {
    File(out, "logs").mkdirs()
    val stale = out.child("logs/latest.log", "a previous run's log")
    out.child("trail.log", "a previous run's trail")

    val evidence = E2EEvidence(out)
    evidence.mark("fresh")

    assertFalse(stale.exists(), "a stale log next to a new failure is worse than no log")
    assertEquals(
        false,
        File(out, "trail.log").readText().contains("previous run"),
        "the trail must not accumulate across runs",
    )
  }

  // ── preserve ────────────────────────────────────────────────────────

  @Test
  fun `preserve copies the server log, the paperplane directory and the transcript`() {
    val server = serverDir()
    server.child("logs/latest.log", "[00:00:01 ERROR]: unsupported class file version")
    server.child(".paperplane/protocol-log.ndjson", """{"dir":"send"}""")
    server.child(".paperplane/companion-error", "Unsupported Paper version")

    val evidence = E2EEvidence(out)
    evidence.preserve(server, "\u001B[32m✓\u001B[0m  Server ready")

    assertEquals(
        "[00:00:01 ERROR]: unsupported class file version",
        File(out, "logs/latest.log").readText(),
    )
    assertEquals("""{"dir":"send"}""", File(out, "paperplane/protocol-log.ndjson").readText())
    assertEquals("Unsupported Paper version", File(out, "paperplane/companion-error").readText())
    assertEquals(
        "✓  Server ready",
        File(out, "terminal.log").readText(),
        "the transcript must be readable, not a wall of escape sequences",
    )
  }

  @Test
  fun `preserve leaves the bulk of the server directory behind`() {
    val server = serverDir()
    // The tree also holds ~90 MB of cached jars and libraries; copying it would make the artifact
    // useless to upload and says nothing the log doesn't.
    server.child("cache/mojang_26.1.2.jar", "pretend jar")
    server.child("versions/26.1.2/paper.jar", "pretend jar")
    server.child("libraries/x/y.jar", "pretend jar")
    server.child("world/region/r.0.0.mca", "pretend region")
    server.child(".paperplane/paperplane-agent.jar", "pretend jar")
    server.child(".paperplane/staged/plugin.jar", "pretend jar")

    E2EEvidence(out).preserve(server, "")

    assertFalse(File(out, "cache").exists())
    assertFalse(File(out, "versions").exists())
    assertFalse(File(out, "libraries").exists())
    assertFalse(File(out, "world").exists())
    assertFalse(
        File(out, "paperplane/paperplane-agent.jar").exists(),
        "jars under .paperplane/ are build output, reproducible without the artifact",
    )
    assertFalse(File(out, "paperplane/staged/plugin.jar").exists())
  }

  @Test
  fun `preserve keeps a JVM crash dump`() {
    val server = serverDir()
    server.child("hs_err_pid123.log", "# A fatal error has been detected")

    E2EEvidence(out).preserve(server, "")

    assertTrue(File(out, "hs_err_pid123.log").exists(), "a crash dump IS the diagnosis")
  }

  @Test
  fun `preserve tails an oversized file instead of skipping or copying it whole`() {
    val server = serverDir()
    // 3 MB of filler, then the part that matters — a runaway log must not cost the failure at
    // its end, nor blow up the artifact.
    server.child("logs/latest.log", "x".repeat(3 * 1024 * 1024) + "\nthe actual stack trace\n")

    E2EEvidence(out).preserve(server, "")

    val copied = File(out, "logs/latest.log")
    assertTrue(
        copied.length() < 3 * 1024 * 1024,
        "the copy must be bounded; got ${copied.length()}",
    )
    val text = copied.readText()
    assertTrue(text.contains("the actual stack trace"), "the tail is the part worth keeping")
    assertTrue(text.startsWith("… truncated"), "truncation must be stated, not silent")
  }

  @Test
  fun `preserve reports what it can when the server directory is empty or missing`() {
    // The skip path and an early crash both land here: nothing was ever written, and collecting
    // evidence must still not throw.
    E2EEvidence(out).preserve(File(tempDir, "never-created"), "boot output")

    assertEquals("boot output", File(out, "terminal.log").readText())
    assertFalse(File(out, "logs/latest.log").exists())
  }

  @Test
  fun `preserve survives an unreadable file without losing the rest`() {
    val server = serverDir()
    // A directory standing in for a file makes the copy fail deterministically on every platform.
    File(server, "logs/latest.log").mkdirs()
    server.child(".paperplane/protocol-log.ndjson", "kept")

    E2EEvidence(out).preserve(server, "transcript")

    assertEquals("kept", File(out, "paperplane/protocol-log.ndjson").readText())
    assertEquals("transcript", File(out, "terminal.log").readText())
  }

  @Test
  fun `write records an arbitrary note`() {
    E2EEvidence(out).write("notes/summary.txt", "outcome: ready")

    assertEquals("outcome: ready", File(out, "notes/summary.txt").readText())
  }

  // ── serverTail ──────────────────────────────────────────────────────

  @Test
  fun `serverTail reads Paper's own log when there is one`() {
    val server = serverDir()
    server.child("logs/latest.log", (1..30).joinToString("\n") { "line $it" })

    val tail = E2EEvidence(out).serverTail(server, "transcript", lines = 3)

    assertTrue(tail.contains("logs/latest.log"), "the tail must name its source; got: $tail")
    assertTrue(tail.contains("line 28\nline 29\nline 30"), "got: $tail")
    assertFalse(tail.contains("line 27"))
  }

  @Test
  fun `serverTail falls back to the console when Paper never opened a log`() {
    // The JVM-rejects-its-own-flags case: the failure is on stdout and log4j never started.
    val transcript =
        "\u001B[31mError\u001B[0m: Unrecognized VM option 'NoSuchFlag'\n\nDid you mean?"

    val tail = E2EEvidence(out).serverTail(serverDir(), transcript)

    assertTrue(tail.contains("server console"), "got: $tail")
    assertTrue(tail.contains("Error: Unrecognized VM option 'NoSuchFlag'"), "got: $tail")
    assertFalse(tail.contains("\u001B"), "escape sequences must not reach the failure message")
  }

  @Test
  fun `serverTail says so when there is no output at all`() {
    assertEquals("(no server output)", E2EEvidence(out).serverTail(serverDir(), "   \n\n"))
  }
}
