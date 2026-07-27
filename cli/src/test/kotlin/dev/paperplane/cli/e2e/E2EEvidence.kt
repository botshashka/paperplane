package dev.paperplane.cli.e2e

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

/**
 * What a real-Paper E2E run leaves behind for whoever has to diagnose it.
 *
 * These tests boot a real server in a `@TempDir` that is deleted on exit, so by the time anyone
 * reads the failure the server's own account of it — `logs/latest.log`, the companion's bootstrap
 * error, the protocol log — is gone. This copies that surface into [dir], which CI already uploads
 * as a build artifact (`cli/build/e2e/`), and which survives locally as well.
 *
 * Two rules follow from what it is for:
 * - **Nothing here may throw.** It runs in a `finally` next to a failure it is trying to explain,
 *   and on the skip path too; an exception raised while collecting evidence would replace the real
 *   failure with a worse one. Every step is independently guarded so one unreadable file cannot
 *   cost the rest.
 * - **[mark] writes through immediately.** A `finally` block does not run when the JVM is killed by
 *   a step timeout, which is exactly what a hang looks like in CI — so the breadcrumb trail has to
 *   be on disk before the hang, not flushed after it.
 *
 * Selective by design: the server directory also holds the cached Paper jar, `versions/` and
 * `libraries/` — around 90 MB of things that say nothing about the failure.
 */
class E2EEvidence(val dir: File = File("build/e2e")) {

  companion object {
    /** Above this, a file is tailed rather than copied — the artifact has to stay uploadable. */
    private const val MAX_BYTES = 2L * 1024 * 1024

    private const val TRAIL_FILE = "trail.log"

    /** Strips the TUI's color/cursor sequences out of a recorded transcript. */
    private val ANSI = Regex("\\u001B\\[[0-9;?]*[ -/]*[@-~]")
  }

  private val startedAt = System.currentTimeMillis()

  init {
    // Start from empty: a previous run's evidence sitting alongside this one's, indistinguishable
    // from it, is worse than no evidence at all.
    runCatching { dir.deleteRecursively() }
    runCatching { dir.mkdirs() }
  }

  /**
   * Appends [stage] to the trail with the elapsed time, flushed on the spot. This is the only part
   * of the record that survives a killed JVM, so it is the trail a hang is read from: the last
   * stage marked is where the run stopped.
   */
  fun mark(stage: String) {
    val elapsed = (System.currentTimeMillis() - startedAt) / 1000.0
    val line = String.format(Locale.ROOT, "[%8.3fs] %s%n", elapsed, stage).replace("\r\n", "\n")
    runCatching { File(dir, TRAIL_FILE).appendText(line) }
  }

  /** Writes [text] to `[dir]/[name]`, creating parents. Best-effort, like everything here. */
  fun write(name: String, text: String) {
    runCatching {
      val target = File(dir, name)
      target.parentFile?.mkdirs()
      target.writeText(text)
    }
  }

  /**
   * Copies the diagnostic surface of [serverDir] — Paper's own log, everything under `.paperplane/`
   * (the protocol log, the companion handshake file, an unconsumed bootstrap error), and any JVM
   * crash dump — plus [transcript], the recorded TUI output.
   *
   * The transcript is not redundant with the log: it holds the server's stdout from before log4j
   * was configured (a JVM that rejects its own flags never opens `latest.log`), and it is the only
   * surviving copy of a `companion-error` that the dial already read and deleted.
   */
  fun preserve(serverDir: File, transcript: String) {
    write("terminal.log", ANSI.replace(transcript, ""))
    copy(File(serverDir, "logs/latest.log"), File(dir, "logs/latest.log"))
    copyTree(File(serverDir, ".paperplane"), File(dir, "paperplane"))
    runCatching {
      serverDir
          .listFiles { f: File -> f.isFile && f.name.startsWith("hs_err_pid") }
          ?.forEach { copy(it, File(dir, it.name)) }
    }
  }

  /**
   * The tail of the server's own log — or of [transcript] when Paper never got far enough to open
   * one — for a failure message that has to stand on its own in console output, before anyone
   * thinks to download an artifact.
   */
  fun serverTail(serverDir: File, transcript: String, lines: Int = 12): String {
    val log = File(serverDir, "logs/latest.log")
    val fromLog = log.isFile
    val text =
        if (fromLog) runCatching { log.readText() }.getOrDefault("")
        else ANSI.replace(transcript, "")
    val tail = text.lines().map { it.trimEnd() }.filter { it.isNotBlank() }.takeLast(lines)
    if (tail.isEmpty()) return "(no server output)"
    val source = if (fromLog) "logs/latest.log" else "server console"
    return tail.joinToString("\n", prefix = "last ${tail.size} lines of $source:\n")
  }

  /** Copies every file under [from], skipping jars — big, and reproducible from the build. */
  private fun copyTree(from: File, to: File) {
    if (!from.isDirectory) return
    runCatching {
      from
          .walkTopDown()
          .filter { it.isFile && it.extension != "jar" }
          .forEach { file -> copy(file, File(to, file.relativeTo(from).path)) }
    }
  }

  private fun copy(from: File, to: File) {
    if (!from.isFile) return
    runCatching {
      to.parentFile?.mkdirs()
      if (from.length() <= MAX_BYTES) from.copyTo(to, overwrite = true) else copyTail(from, to)
    }
  }

  /** Keeps the last [MAX_BYTES] of an oversized file, under a header saying so. */
  private fun copyTail(from: File, to: File) {
    val length = from.length()
    val bytes = ByteArray(MAX_BYTES.toInt())
    RandomAccessFile(from, "r").use {
      it.seek(length - MAX_BYTES)
      it.readFully(bytes)
    }
    to.writeText("… truncated: the last $MAX_BYTES bytes of $length …\n")
    to.appendBytes(bytes)
  }
}
