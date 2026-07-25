package dev.paperplane.cli.util

import java.util.concurrent.TimeUnit

object JavaRuntimeUtil {
  private const val JBR_CHECK_TIMEOUT_SECONDS = 5L

  /**
   * Matches the version from `java -version`'s first line, which quotes it: `openjdk version "25"
   * 2025-09-16` / `openjdk version "21.0.10" 2026-01-20`. Both the bare-major and dotted forms are
   * in the wild, so the trailing segments are optional.
   */
  private val VERSION_PATTERN = Regex("""version\s+"(\d+)(?:\.(\d+))?""")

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
      try {
        val proc = ProcessBuilder(javaBin, "-version").redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        proc.waitFor(JBR_CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        output
      } catch (_: Exception) {
        null
      }
}
