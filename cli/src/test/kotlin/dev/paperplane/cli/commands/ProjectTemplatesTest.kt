package dev.paperplane.cli.commands

import dev.paperplane.cli.Versions
import dev.paperplane.cli.config.PaperPlaneConfig
import dev.paperplane.cli.ui.RecordingTerminal
import dev.paperplane.cli.ui.TerminalUI
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ProjectTemplatesTest {

  @TempDir lateinit var tempDir: File
  private val ui = TerminalUI(RecordingTerminal())

  @Test
  fun `generated paperplane yml parses cleanly`() {
    val yml = ProjectTemplates.paperplaneYml("1.21", "hot-reload", "auto")
    File(tempDir, "paperplane.yml").writeText(yml)

    val config = PaperPlaneConfig.load(tempDir, ui)

    assertEquals("1.21", config.server.version)
    // The template ships with the full server.properties replicated. Spot-check the
    // PaperPlane overrides and a vanilla default to confirm both came through.
    assertEquals("4", config.server.properties["view-distance"])
    assertEquals("flat", config.server.properties["level-type"])
    assertEquals("PaperPlane Dev Server", config.server.properties["motd"])
    assertEquals(
        "easy",
        config.server.properties["difficulty"],
        "vanilla default should pass through",
    )
    assertEquals(
        "survival",
        config.server.properties["gamemode"],
        "vanilla default should pass through",
    )
    assertTrue(config.server.ops.isEmpty())
  }

  @Test
  fun `scaffolded readme only references commands that exist`() {
    val readme = ProjectTemplates.readme("MyPlugin")

    assertTrue(readme.contains("ppl dev"))
    assertTrue(readme.contains("./gradlew test"), "testing story is plain Gradle until Windtunnel")
    // ppl test and ppl format were stripped from the CLI; the scaffolded
    // README must not point users at commands that no longer exist.
    assertFalse(readme.contains("ppl test"))
    assertFalse(readme.contains("ppl format"))
  }

  // ── dependency coordinates per Paper version scheme ────────────────

  private fun buildGradleFor(paperVersion: String, isKotlin: Boolean = false): String =
      ProjectTemplates.buildGradle(
          className = "Demo",
          packageName = "com.example.demo",
          author = "example",
          paperVersion = paperVersion,
          isKotlin = isKotlin,
      )

  @Test
  fun `legacy Paper scaffolds the R01 SNAPSHOT paper-api coordinate`() {
    val gradle = buildGradleFor("1.21.11")

    assertTrue(
        gradle.contains("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT"),
        "1.x must keep the -R0.1-SNAPSHOT coordinate:\n$gradle",
    )
  }

  @Test
  fun `date-scheme Paper scaffolds the dynamic build coordinate`() {
    // 26.x publishes no -R0.1-SNAPSHOT and no floating alias — every coordinate is build-pinned, so
    // the scaffold has to use Gradle's dynamic form or the very first build fails to resolve.
    val gradle = buildGradleFor("26.1.2")

    assertTrue(
        gradle.contains("io.papermc.paper:paper-api:26.1.2.build.+"),
        "26.x must use the dynamic build coordinate:\n$gradle",
    )
    assertFalse(gradle.contains("R0.1-SNAPSHOT"), "26.x has no -R0.1-SNAPSHOT coordinate")
  }

  @Test
  fun `mockbukkit artifact and pin track the Paper version scheme`() {
    // The two artifacts do not share a version range: mockbukkit-v1.21 stops at 4.110.0 and
    // mockbukkit-v26.1.2 starts at 4.111.1, so name and pin must move together.
    assertTrue(
        buildGradleFor("1.21.11")
            .contains("org.mockbukkit.mockbukkit:mockbukkit-v1.21:${Versions.MOCKBUKKIT_LEGACY}"),
    )
    assertTrue(
        buildGradleFor("26.1.2")
            .contains(
                "org.mockbukkit.mockbukkit:mockbukkit-v26.1.2:${Versions.MOCKBUKKIT_DATE_SCHEME}"
            ),
    )
  }

  @Test
  fun `java toolchain tracks the Paper version's JVM floor`() {
    assertTrue(
        buildGradleFor("1.21.11").contains("JavaLanguageVersion.of(21)"),
        "1.x runs on Java 21",
    )
    assertTrue(
        buildGradleFor("26.1.2").contains("JavaLanguageVersion.of(25)"),
        "26.x requires Java 25 — scaffolding 21 dies at server start",
    )
  }

  @Test
  fun `kotlin jvm toolchain tracks the Paper version's JVM floor`() {
    assertTrue(buildGradleFor("1.21.11", isKotlin = true).contains("jvmToolchain(21)"))
    assertTrue(buildGradleFor("26.1.2", isKotlin = true).contains("jvmToolchain(25)"))
  }
}
