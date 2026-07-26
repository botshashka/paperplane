package dev.paperplane.cli.util

import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object JavaRuntimeUtil {
  private const val PROBE_TIMEOUT_SECONDS = 5L

  /**
   * Matches the version from `java -version`'s first line, which quotes it: `openjdk version "25"
   * 2025-09-16` / `openjdk version "21.0.10" 2026-01-20`. Both the bare-major and dotted forms are
   * in the wild, so the trailing segments are optional.
   */
  private val VERSION_PATTERN = Regex("""version\s+"(\d+)(?:\.(\d+))?""")

  /**
   * `java -version` banners, keyed by binary path. Both [checkIsJbr] and [majorVersion] read the
   * same banner and the dev server calls both while resolving one JVM, so without this the same
   * subprocess runs twice at boot.
   */
  private val probes = ConcurrentHashMap<String, Optional<String>>()

  fun checkIsJbr(javaBin: String): Boolean =
      probe(javaBin)?.let {
        it.contains("JetBrains", ignoreCase = true) || it.contains("JBR", ignoreCase = true)
      } ?: false

  /**
   * The feature release of [javaBin] (25, 21, …), or null if it could not be determined.
   *
   * Handles the pre-9 `1.8.0_xxx` form by reading the second segment, so an ancient JVM reports 8
   * rather than 1 — which would otherwise read as *newer* than it is under a numeric comparison.
   */
  fun majorVersion(javaBin: String): Int? {
    val match = probe(javaBin)?.let(VERSION_PATTERN::find) ?: return null
    val major = match.groupValues[1].toIntOrNull()
    return if (major == 1) match.groupValues[2].toIntOrNull() else major
  }

  /** Runs `java -version` and returns its combined output, or null if the binary is unusable. */
  private fun probe(javaBin: String): String? =
      probes.computeIfAbsent(javaBin) { Optional.ofNullable(runProbe(it)) }.orElse(null)

  private fun runProbe(javaBin: String): String? {
    var proc: Process? = null
    return try {
      proc = ProcessBuilder(javaBin, "-version").redirectErrorStream(true).start()
      // Wait first, then read. Reading to EOF up front would block forever on a binary that never
      // closes stdout (a wrapper script, something waiting on stdin), leaving the timeout below
      // unreachable — and this now runs on the dev server's boot path.
      //
      // Safe only because a `java -version` banner is a few hundred bytes, far short of the 64KB
      // pipe buffer that would make the child block on write while we wait for it to exit. Do not
      // reuse this order for a command with unbounded output.
      val exited = proc.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      if (!exited) return null
      proc.inputStream.bufferedReader().use { it.readText() }
    } catch (_: Exception) {
      null
    } finally {
      proc?.destroyForcibly()
    }
  }
}
