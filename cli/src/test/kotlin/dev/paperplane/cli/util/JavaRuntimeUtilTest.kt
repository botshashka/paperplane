package dev.paperplane.cli.util

import dev.paperplane.cli.testing.fakeJavaBinary
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class JavaRuntimeUtilTest {

  @TempDir lateinit var tempDir: File

  private fun fakeJava(output: String): String = fakeJavaBinary(tempDir, output)

  // ── majorVersion ──────────────────────────────────────────────────

  @Test
  @DisabledOnOs(OS.WINDOWS) // shell-script stubs; the parser itself is platform-independent
  fun `majorVersion reads a bare-major banner`() {
    val java =
        fakeJava(
            """
            openjdk version "25" 2025-09-16 LTS
            OpenJDK Runtime Environment Temurin-25+36 (build 25+36-LTS)
            """
                .trimIndent()
        )

    assertEquals(25, JavaRuntimeUtil.majorVersion(java))
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  fun `majorVersion reads a dotted banner`() {
    val java =
        fakeJava(
            """
            openjdk version "21.0.10" 2026-01-20 LTS
            OpenJDK Runtime Environment Temurin-21.0.10+7 (build 21.0.10+7-LTS)
            """
                .trimIndent()
        )

    assertEquals(21, JavaRuntimeUtil.majorVersion(java))
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  fun `majorVersion reads the pre-9 1x form as its second segment`() {
    // "1.8.0_411" must report 8, not 1 — reporting 1 would compare as *older than everything*,
    // which happens to be right, but for 1.9 it would read as newer than 25.
    val java = fakeJava("""java version "1.8.0_411"""")

    assertEquals(8, JavaRuntimeUtil.majorVersion(java))
  }

  @Test
  fun `majorVersion returns null for a binary that does not exist`() {
    assertNull(JavaRuntimeUtil.majorVersion(File(tempDir, "no-such-java").absolutePath))
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  fun `majorVersion returns null for unparseable output`() {
    assertNull(JavaRuntimeUtil.majorVersion(fakeJava("not a version banner at all")))
  }

  @Test
  fun `majorVersion agrees with the running JVM`() {
    // Golden check against a real JVM rather than a stub: the banner format is the thing most
    // likely to drift, and this machine always has one to hand.
    val realJava =
        File(System.getProperty("java.home"), "bin/java").let {
          if (it.exists()) it else File(System.getProperty("java.home"), "bin/java.exe")
        }

    assertEquals(Runtime.version().feature(), JavaRuntimeUtil.majorVersion(realJava.absolutePath))
  }

  // ── checkIsJbr ────────────────────────────────────────────────────

  @Test
  @DisabledOnOs(OS.WINDOWS)
  fun `checkIsJbr detects a JetBrains banner`() {
    val java = fakeJava("""openjdk version "21.0.6" 2025-01-21 JetBrains Runtime""")

    assertTrue(JavaRuntimeUtil.checkIsJbr(java))
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  fun `checkIsJbr detects a bare JBR banner`() {
    // The JetBrains arm short-circuits before the JBR arm, so only a banner without "JetBrains"
    // exercises the second half of the condition.
    assertTrue(JavaRuntimeUtil.checkIsJbr(fakeJava("""openjdk version "21.0.6" JBR-21.0.6""")))
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  fun `checkIsJbr is false for a stock banner`() {
    assertFalse(JavaRuntimeUtil.checkIsJbr(fakeJava("""openjdk version "25" 2025-09-16 LTS""")))
  }

  @Test
  fun `checkIsJbr is false for a binary that does not exist`() {
    assertFalse(JavaRuntimeUtil.checkIsJbr(File(tempDir, "no-such-java").absolutePath))
  }
}
