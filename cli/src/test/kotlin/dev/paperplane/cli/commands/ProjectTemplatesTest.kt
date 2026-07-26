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

  private fun buildGradleFor(
      paperVersion: String,
      isKotlin: Boolean = false,
      javaRelease: Int = Versions.minimumJava(paperVersion),
      stable: Boolean = true,
  ): String =
      ProjectTemplates.buildGradle(
          className = "Demo",
          packageName = "com.example.demo",
          author = "example",
          paperVersion = paperVersion,
          isKotlin = isKotlin,
          javaRelease = javaRelease,
          stable = stable,
      )

  @Test
  fun `settingsGradle adds the foojay resolver only when asked`() {
    assertFalse(ProjectTemplates.settingsGradle("demo").contains("foojay"))

    val withResolver = ProjectTemplates.settingsGradle("demo", toolchainDownload = true)

    assertTrue(withResolver.contains("org.gradle.toolchains.foojay-resolver-convention"))
    assertTrue(withResolver.contains(Versions.FOOJAY_RESOLVER))
    assertTrue(withResolver.contains("""rootProject.name = "demo""""))
  }

  @Test
  fun `a pre-release scaffolds without MockBukkit`() {
    // MockBukkit publishes one artifact per api-version and does not backfill, so there is no
    // mockbukkit-v26.2 while 26.2 is on the beta channel. Emitting it would scaffold a project
    // whose test compilation cannot resolve.
    val gradle = buildGradleFor("26.2", stable = false)

    assertFalse(gradle.contains("mockbukkit-v26.2:"), "no MockBukkit coordinate:\n$gradle")
    assertTrue(gradle.contains("MockBukkit has no release for Paper 26.2 yet"))
    // The rest of the test setup must survive the omission.
    assertTrue(gradle.contains("org.junit.jupiter:junit-jupiter"))
    assertTrue(gradle.contains("io.papermc.paper:paper-api:26.2.build.+"))
  }

  @Test
  fun `the scaffolded toolchain follows the java floor it is given`() {
    // Supplied by the caller from Fill rather than derived here, so a future Paper raising the
    // floor lands in the scaffold without a PaperPlane release.
    assertTrue(buildGradleFor("26.1.2", javaRelease = 29).contains("JavaLanguageVersion.of(29)"))
    assertTrue(buildGradleFor("1.21.11").contains("JavaLanguageVersion.of(21)"))
  }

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
