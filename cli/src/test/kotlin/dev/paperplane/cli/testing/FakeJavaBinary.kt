package dev.paperplane.cli.testing

import java.io.File

/**
 * Writes an executable stub that prints [banner] the way a real JVM prints `java -version` — on
 * stderr, which is why the probe merges the two streams.
 *
 * Lets the version/vendor parsing be exercised against JVMs this machine does not have installed.
 * POSIX-only (it is a `/bin/sh` script), so callers must carry `@DisabledOnOs(OS.WINDOWS)`; the
 * parsing under test is platform-independent.
 */
fun fakeJavaBinary(dir: File, banner: String): String {
  val script = File(dir, "fake-java-${banner.hashCode()}.sh")
  script.writeText("#!/bin/sh\ncat >&2 <<'BANNER'\n$banner\nBANNER\n")
  script.setExecutable(true)
  return script.absolutePath
}

/** A stub reporting [major] as its feature release, in the modern `version "25.0.1"` spelling. */
fun fakeJavaBinary(dir: File, major: Int): String =
    fakeJavaBinary(dir, """openjdk version "$major.0.1" 2026-01-01""")
