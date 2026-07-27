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
      mockbukkit: MockBukkitDependency? = pinnedMockbukkit(paperVersion),
  ): String =
      ProjectTemplates.buildGradle(
          className = "Demo",
          packageName = "com.example.demo",
          author = "example",
          paperVersion = paperVersion,
          isKotlin = isKotlin,
          javaRelease = javaRelease,
          mockbukkit = mockbukkit,
      )

  /** Stands in for a [MockBukkitCatalog] hit, without reaching Maven Central. */
  private fun pinnedMockbukkit(paperVersion: String): MockBukkitDependency? =
      Versions.mockbukkitOfflinePin(paperVersion)?.let {
        MockBukkitDependency(Versions.mockbukkitArtifact(paperVersion), it)
      }

  @Test
  fun `settingsGradle adds the foojay resolver only when asked`() {
    assertFalse(ProjectTemplates.settingsGradle("demo").contains("foojay"))

    val withResolver = ProjectTemplates.settingsGradle("demo", toolchainDownload = true)

    assertTrue(withResolver.contains("org.gradle.toolchains.foojay-resolver-convention"))
    assertTrue(withResolver.contains(Versions.FOOJAY_RESOLVER))
    assertTrue(withResolver.contains("""rootProject.name = "demo""""))
  }

  @Test
  fun `a Paper with no MockBukkit artifact scaffolds without one`() {
    // Paper 26.2 is STABLE and mockbukkit-v26.2 still 404s, which is why the decision comes from
    // Maven Central rather than Paper's release channel.
    val gradle = buildGradleFor("26.2", mockbukkit = null)

    assertFalse(gradle.contains("mockbukkit-v26.2:"), "no MockBukkit coordinate:\n$gradle")
    assertTrue(gradle.contains("MockBukkit has no release for Paper 26.2 yet"))
    assertTrue(
        gradle.contains("org.mockbukkit.mockbukkit:mockbukkit-v26.2"),
        "the note must name the artifact to watch for:\n$gradle",
    )
    // The stale claim this replaced blamed pre-release-ness, which was never the predictor.
    assertFalse(gradle.contains("pre-release"), "lag is scheduling, not channel:\n$gradle")
    // The rest of the test setup must survive the omission.
    assertTrue(gradle.contains("org.junit.jupiter:junit-jupiter"))
    assertTrue(gradle.contains("io.papermc.paper:paper-api:26.2.build.+"))
  }

  @Test
  fun `the omitted-MockBukkit note is commented out in the build file`() {
    // An uncommented explanation would be a Gradle syntax error, which is a worse first build than
    // the unresolvable coordinate it replaced.
    val gradle = buildGradleFor("26.2", mockbukkit = null)

    val noteLines = gradle.lines().filter { it.contains("MockBukkit") }
    assertTrue(noteLines.isNotEmpty())
    noteLines.forEach { assertTrue(it.trimStart().startsWith("//"), "uncommented: $it") }
  }

  @Test
  fun `the scaffolded test drops MockBukkit exactly when the dependency does`() {
    // The two must agree. Emitting the MockBukkit test while omitting the dependency is not a
    // degraded scaffold but a broken one: compileTestJava fails with "package
    // org.mockbukkit.mockbukkit does not exist".
    val javaWithout = ProjectTemplates.testPluginJava("com.example.demo", "Demo", "26.2", null)
    val ktWithout = ProjectTemplates.testPluginKt("com.example.demo", "Demo", "26.2", null)

    listOf(javaWithout, ktWithout).forEach { source ->
      // The note names the artifact to watch for, so "mentions org.mockbukkit" is expected. What
      // must not appear is an import or a call — those are what fail to compile.
      val code = source.lines().filterNot { it.trimStart().startsWith("//") }
      assertTrue(
          code.none { it.contains("org.mockbukkit") },
          "must not import MockBukkit:\n$source",
      )
      assertTrue(code.none { it.contains("MockBukkit.") }, "must not call MockBukkit:\n$source")
      assertTrue(source.contains("MockBukkit has no release for Paper 26.2 yet"))
      assertTrue(source.contains("org.junit.jupiter.api.Test"), "still a real JUnit test:\n$source")
    }
    assertTrue(javaWithout.contains("JavaPlugin.class.isAssignableFrom(Demo.class)"))
    assertTrue(ktWithout.contains("JavaPlugin::class.java.isAssignableFrom(Demo::class.java)"))
  }

  @Test
  fun `the scaffolded test loads through MockBukkit when it is available`() {
    val dep = MockBukkitDependency("mockbukkit-v26.1.2", "4.114.0")

    val java = ProjectTemplates.testPluginJava("com.example.demo", "Demo", "26.1.2", dep)
    val kt = ProjectTemplates.testPluginKt("com.example.demo", "Demo", "26.1.2", dep)

    assertTrue(java.contains("import org.mockbukkit.mockbukkit.MockBukkit;"))
    assertTrue(java.contains("MockBukkit.load(Demo.class)"))
    assertTrue(kt.contains("import org.mockbukkit.mockbukkit.MockBukkit"))
    assertTrue(kt.contains("MockBukkit.load(Demo::class.java)"))
  }

  @Test
  fun `the MockBukkit-free test keeps its package declaration first`() {
    // The note is substituted after trimIndent; a multi-line value interpolated into the literal
    // would flatten the indentation and could displace the package statement.
    val java = ProjectTemplates.testPluginJava("com.example.demo", "Demo", "26.2", null)
    val kt = ProjectTemplates.testPluginKt("com.example.demo", "Demo", "26.2", null)

    assertTrue(java.startsWith("package com.example.demo;\n"), "bad header:\n$java")
    assertTrue(kt.startsWith("package com.example.demo\n"), "bad header:\n$kt")
    assertTrue(java.contains("\nclass DemoTest {\n"), "class must be at column 0:\n$java")
    assertTrue(kt.contains("\nclass DemoTest {\n"), "class must be at column 0:\n$kt")
    assertTrue(java.contains("\n    @Test\n"), "body indent preserved:\n$java")
  }

  @Test
  fun `the scaffolded Kotlin plugin class is open`() {
    // MockBukkit.load generates a ByteBuddy subclass of the plugin class. Kotlin's default-final
    // classes fail that with "Cannot subclass primitive, array or final types", so the scaffolded
    // Kotlin project's own test could never pass without this.
    val source = ProjectTemplates.mainPluginKt("com.example.demo", "Demo", "Demo")

    assertTrue(source.contains("open class Demo : JavaPlugin()"), source)
  }

  @Test
  fun `the scaffolded build file is indented consistently`() {
    // The multi-line blocks are substituted after trimIndent. Interpolating them into the literal
    // instead lowers the common indent trimIndent strips, which dedented every generated block to
    // column 0 while leaving the surrounding braces at 4 — valid Kotlin DSL, but the first file a
    // new user opens.
    listOf(buildGradleFor("26.1.2"), buildGradleFor("26.1.2", isKotlin = true)).forEach { gradle ->
      val lines = gradle.lines().filter { it.isNotBlank() }
      assertTrue(
          lines.none { it.startsWith(" ") && !it.startsWith("    ") },
          "no half-indented lines:\n$gradle",
      )
      listOf("plugins {", "dependencies {", "repositories {", "paperplane {").forEach { open ->
        assertTrue(lines.contains(open), "`$open` must sit at column 0:\n$gradle")
      }
      // Block contents nest one level under their opening brace.
      assertTrue(lines.contains("    java"), "plugin entries indented once:\n$gradle")
      assertTrue(
          lines.any { it == "    compileOnly(\"io.papermc.paper:paper-api:26.1.2.build.+\")" },
          "dependency entries indented once:\n$gradle",
      )
    }
  }

  @Test
  fun `the kotlin scaffold nests its toolchain and spotless blocks at top level`() {
    val gradle = buildGradleFor("26.1.2", isKotlin = true).lines()

    assertTrue(gradle.contains("kotlin {"), "kotlin block at column 0")
    assertTrue(gradle.contains("    jvmToolchain(25)"))
    assertTrue(gradle.contains("spotless {"), "spotless block at column 0")
    assertTrue(gradle.contains("        ktfmt()"), "ktfmt nested two levels")
    // spotlessCheck runs as part of `check`; policing the generated build script would fail the
    // new project's very first build, since ktfmt reformats it heavily.
    assertFalse(gradle.contains("kotlinGradle"), "spotless must not police *.gradle.kts")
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
  fun `the emitted mockbukkit coordinate is whatever the catalog resolved`() {
    // The artifact and its version travel together as one resolved fact, so the template cannot
    // pair a name from one artifact with a release range from another.
    val gradle =
        buildGradleFor("26.2", mockbukkit = MockBukkitDependency("mockbukkit-v26.2", "4.120.0"))

    assertTrue(gradle.contains("org.mockbukkit.mockbukkit:mockbukkit-v26.2:4.120.0"))
  }

  @Test
  fun `mockbukkit artifact and pin track the Paper version scheme`() {
    // The two artifacts do not share a version range: mockbukkit-v1.21 stops at 4.110.0 and
    // mockbukkit-v26.1.2 starts at 4.111.1, so name and pin must move together.
    assertTrue(
        buildGradleFor("1.21.11")
            .contains(
                "org.mockbukkit.mockbukkit:mockbukkit-v1.21:" +
                    Versions.MOCKBUKKIT_OFFLINE_PINS["mockbukkit-v1.21"]
            ),
    )
    assertTrue(
        buildGradleFor("26.1.2")
            .contains(
                "org.mockbukkit.mockbukkit:mockbukkit-v26.1.2:" +
                    Versions.MOCKBUKKIT_OFFLINE_PINS["mockbukkit-v26.1.2"]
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
