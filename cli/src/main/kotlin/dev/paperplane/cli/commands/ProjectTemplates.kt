package dev.paperplane.cli.commands

import dev.paperplane.cli.Versions
import java.io.File

internal object ProjectTemplates {

  /**
   * `pluginManagement` block that lets a generated project resolve the `dev.paperplane` Gradle
   * plugin from `~/.m2`. Shared between [settingsGradle] (new projects) and [InitCommand] (existing
   * projects) so the two sources of truth stay in sync.
   */
  const val PLUGIN_MANAGEMENT_BLOCK =
      """pluginManagement {
    repositories {
        mavenLocal()
        gradlePluginPortal()
    }
}

"""

  /**
   * Returns true if the dev.paperplane gradle plugin is available in the local Maven repo for the
   * current paperplane version. When true, generated projects need `mavenLocal()` in their
   * pluginManagement repositories to resolve it. Released paperplane installs (where the plugin
   * lives on the Gradle Plugin Portal) won't have it locally → no mavenLocal needed.
   */
  fun gradlePluginInMavenLocal(): Boolean {
    val home = System.getProperty("user.home") ?: return false
    val version = Versions.paperplaneVersion()
    val artifactDir =
        File("$home/.m2/repository/dev/paperplane/dev.paperplane.gradle.plugin/$version")
    return artifactDir.isDirectory
  }

  fun writeTemplate(projectDir: File, path: String, content: String) {
    val file = File(projectDir, path)
    file.parentFile.mkdirs()
    file.writeText(content)
  }

  /**
   * Renders `build.gradle.kts`.
   *
   * [javaRelease] is Paper's own floor for [paperVersion] — supplied by the caller because it comes
   * from Fill when reachable. Scaffolding the wrong toolchain produces a project that compiles and
   * then dies at server start with an `UnsupportedClassVersionError`.
   *
   * [mockbukkit] is the MockBukkit release [MockBukkitCatalog] confirmed exists, or null when there
   * is none for this Paper; see [buildDependenciesBlock]. The same value must reach
   * [testPluginJava] / [testPluginKt] — they are one decision.
   */
  fun buildGradle(
      className: String,
      packageName: String,
      author: String,
      paperVersion: String,
      isKotlin: Boolean,
      javaRelease: Int = Versions.minimumJava(paperVersion),
      mockbukkit: MockBukkitDependency? = null,
  ): String {
    val plugins = buildPluginsBlock(isKotlin)
    val kotlinBlock = buildKotlinToolchainBlock(isKotlin, javaRelease)
    val spotlessBlock = buildSpotlessBlock(isKotlin)
    val deps = buildDependenciesBlock(paperVersion, isKotlin, mockbukkit)
    return renderBuildGradleTemplate(
        className = className,
        packageName = packageName,
        author = author,
        plugins = plugins,
        javaRelease = javaRelease,
        kotlinBlock = kotlinBlock,
        spotlessBlock = spotlessBlock,
        deps = deps,
    )
  }

  private fun buildPluginsBlock(isKotlin: Boolean): String =
      buildList {
            add("java")
            if (isKotlin) {
              add("kotlin(\"jvm\") version \"${Versions.KOTLIN}\"")
              add("id(\"com.gradleup.shadow\") version \"${Versions.SHADOW}\"")
              add("id(\"com.diffplug.spotless\") version \"${Versions.SPOTLESS}\"")
            }
            add("id(\"dev.paperplane\") version \"${Versions.paperplaneVersion()}\"")
          }
          .joinToString("\n") { "    $it" }

  // Blocks are written at their final indentation — top level at column 0, one nesting level at
  // 4 — because they are substituted into the template *after* trimIndent, never interpolated
  // into it. See [renderBuildGradleTemplate].
  private fun buildKotlinToolchainBlock(isKotlin: Boolean, javaRelease: Int): String =
      if (isKotlin) "\n\nkotlin {\n    jvmToolchain($javaRelease)\n}" else ""

  /**
   * Spotless policies the Kotlin sources under `src` only — deliberately not the build script.
   *
   * `spotlessCheck` runs as part of `check`, so anything it polices must already be ktfmt-clean the
   * moment `ppl create` finishes, or the new project fails its own first `./gradlew build`. Source
   * templates are easy to keep clean. A build script is not: ktfmt collapses the nested `java` and
   * `toolchain` blocks onto one line and re-indents everything to two spaces, so keeping the
   * generated build script byte-identical to ktfmt's output would mean shipping a deliberately less
   * readable template *and* re-breaking every scaffold whenever ktfmt changes its mind. Formatting
   * the code the user writes is the part that earns its keep.
   */
  private fun buildSpotlessBlock(isKotlin: Boolean): String =
      if (!isKotlin) ""
      else
          buildString {
            append("\n\nspotless {")
            append("\n    kotlin {")
            append("\n        target(\"src/**/*.kt\")")
            append("\n        ktfmt()")
            append("\n    }")
            append("\n}")
          }

  /**
   * Why a scaffold has no MockBukkit, phrased for a generated file and shared by `build.gradle.kts`
   * and the test source.
   *
   * Shared on purpose: omitting the dependency while still scaffolding a test that imports
   * MockBukkit is not a degraded scaffold, it is a broken one — `compileTestJava` fails with
   * "package org.mockbukkit.mockbukkit does not exist". The two files have to move together, so
   * they read from one string.
   */
  internal fun mockbukkitAbsentNote(paperVersion: String, indent: String): List<String> {
    val artifact = Versions.mockbukkitArtifact(paperVersion)
    return listOf(
        "${indent}MockBukkit has no release for Paper $paperVersion yet. It publishes one",
        "${indent}artifact per api-version on its own schedule and never backfills, so it can",
        "${indent}lag a Paper release by a while. Once org.mockbukkit.mockbukkit:$artifact",
        "${indent}ships, add it as a testImplementation dependency and you can load the plugin",
        "${indent}into a mock server with MockBukkit.load(...).",
    )
  }

  /**
   * Emits the confirmed [mockbukkit] coordinate, or a comment explaining its absence.
   *
   * The caller decides by asking Maven Central ([MockBukkitCatalog]) rather than by reading Paper's
   * release channel. Channel was the old proxy and it was wrong: Paper 26.2 went STABLE while
   * `mockbukkit-v26.2` still 404d, so the newest version the picker recommends scaffolded a build
   * that could not resolve.
   *
   * Substituting a near-miss artifact is not an option — pairing `mockbukkit-v26.1.2` with
   * paper-api 26.2 resolves and then dies on the scaffolded test's first line with
   * `ServiceConfigurationError: ... RegistryAccessMock could not be instantiated`. A green build
   * with no MockBukkit beats a red one with the wrong MockBukkit.
   */
  private fun buildDependenciesBlock(
      paperVersion: String,
      isKotlin: Boolean,
      mockbukkit: MockBukkitDependency?,
  ): String {
    val paperApi = "io.papermc.paper:paper-api:${Versions.paperApiCoordinate(paperVersion)}"
    return buildList {
          if (isKotlin) add("    implementation(kotlin(\"stdlib\"))")
          add("    compileOnly(\"$paperApi\")")
          add("")
          add("    testImplementation(\"$paperApi\")")
          if (mockbukkit != null) {
            add("    testImplementation(\"${mockbukkit.coordinate}\")")
          } else {
            addAll(mockbukkitAbsentNote(paperVersion, indent = "    // "))
          }
          add("    testImplementation(\"org.junit.jupiter:junit-jupiter:${Versions.JUNIT}\")")
          add(
              "    testRuntimeOnly(\"org.junit.platform:junit-platform-launcher:${Versions.JUNIT}\")"
          )
          if (isKotlin) add("    testImplementation(\"org.jetbrains.kotlin:kotlin-test\")")
        }
        .joinToString("\n")
  }

  private fun renderBuildGradleTemplate(
      className: String,
      packageName: String,
      author: String,
      plugins: String,
      javaRelease: Int,
      kotlinBlock: String,
      spotlessBlock: String,
      deps: String,
  ): String {
    // The multi-line blocks are substituted after trimIndent, never interpolated into the literal.
    // Kotlin interpolates first, so a value whose lines are indented less than the template's own
    // body lowers the common indent trimIndent then strips from *everything* — which is how the
    // scaffolded build.gradle.kts ended up with `plugins {` at column 4 and `id(...)` at column 0.
    return """
        plugins {
        %%PLUGINS%%
        }

        group = "$packageName"
        version = "1.0.0"

        java {
            toolchain {
                languageVersion.set(JavaLanguageVersion.of($javaRelease))
            }
        }%%KOTLIN%%%%SPOTLESS%%

        repositories {
            mavenCentral()
            maven("https://repo.papermc.io/repository/maven-public/")
        }

        dependencies {
        %%DEPS%%
        }

        paperplane {
            mainClass.set("$packageName.$className")
            pluginName.set("$className")
            authors.set(listOf("$author"))
        }

        tasks.withType<Test> {
            useJUnitPlatform()
        }
    """
        .trimIndent()
        .replace("%%PLUGINS%%", plugins)
        .replace("%%KOTLIN%%", kotlinBlock)
        .replace("%%SPOTLESS%%", spotlessBlock)
        .replace("%%DEPS%%", deps) + "\n"
  }

  /**
   * Teaches Gradle where to fetch a JDK when the project's toolchain is not installed locally.
   *
   * Gradle refuses to guess: without a resolver it fails with "No matching toolchains found" rather
   * than downloading anything. Harmless when the JDK *is* present — Gradle prefers a local match
   * and only reaches the network when there is none.
   */
  const val FOOJAY_RESOLVER_BLOCK =
      """plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "${Versions.FOOJAY_RESOLVER}"
}

"""

  /**
   * [toolchainDownload] adds [FOOJAY_RESOLVER_BLOCK]; see [CreateCommand] for when it is offered.
   */
  fun settingsGradle(projectName: String, toolchainDownload: Boolean = false): String {
    val pluginMgmt = if (gradlePluginInMavenLocal()) PLUGIN_MANAGEMENT_BLOCK else ""
    val toolchains = if (toolchainDownload) FOOJAY_RESOLVER_BLOCK else ""
    return pluginMgmt + toolchains + "rootProject.name = \"$projectName\"\n"
  }

  fun mainPluginJava(packageName: String, className: String, displayName: String) =
      """
        package $packageName;

        import org.bukkit.plugin.java.JavaPlugin;

        public class $className extends JavaPlugin {
            @Override
            public void onEnable() {
                saveDefaultConfig();
                getLogger().info("$displayName enabled!");
            }

            @Override
            public void onDisable() {
                getLogger().info("$displayName disabled!");
            }
        }
    """
          .trimIndent() + "\n"

  // The Kotlin scaffold applies spotless with ktfmt, and `check` (so `build`) runs
  // spotlessKotlinCheck — so these templates must already be ktfmt-clean or a freshly created
  // project fails its own first build. That means 2-space indents and ASCII-sorted imports
  // (`kotlin.*` before `org.*`), which is why they do not match the 4-space Java templates.
  fun mainPluginKt(packageName: String, className: String, displayName: String) =
      """
        package $packageName

        import org.bukkit.plugin.java.JavaPlugin

        // `open` because Kotlin classes are final by default and MockBukkit loads a plugin by
        // generating a ByteBuddy subclass of it — a final class fails the scaffolded test with
        // "Cannot subclass primitive, array or final types".
        open class $className : JavaPlugin() {
          override fun onEnable() {
            saveDefaultConfig()
            logger.info("$displayName enabled!")
          }

          override fun onDisable() {
            logger.info("$displayName disabled!")
          }
        }
    """
          .trimIndent() + "\n"

  /**
   * The scaffolded test. Loads the plugin into a mock server when [mockbukkit] is available;
   * otherwise falls back to a test that needs only paper-api, so `./gradlew test` is green either
   * way — see [mockbukkitAbsentNote].
   */
  fun testPluginJava(
      packageName: String,
      className: String,
      paperVersion: String,
      mockbukkit: MockBukkitDependency?,
  ): String {
    if (mockbukkit == null) {
      return testPluginWithoutMockBukkitJava(packageName, className, paperVersion)
    }
    return """
        package $packageName;

        import org.junit.jupiter.api.AfterEach;
        import org.junit.jupiter.api.BeforeEach;
        import org.junit.jupiter.api.Test;
        import org.mockbukkit.mockbukkit.MockBukkit;
        import org.mockbukkit.mockbukkit.ServerMock;

        import static org.junit.jupiter.api.Assertions.assertNotNull;

        class ${className}Test {
            private ServerMock server;
            private $className plugin;

            @BeforeEach
            void setUp() {
                server = MockBukkit.mock();
                plugin = MockBukkit.load(${className}.class);
            }

            @AfterEach
            void tearDown() {
                MockBukkit.unmock();
            }

            @Test
            void pluginLoads() {
                assertNotNull(plugin);
            }
        }
    """
        .trimIndent() + "\n"
  }

  private fun testPluginWithoutMockBukkitJava(
      packageName: String,
      className: String,
      paperVersion: String,
  ): String {
    // Substituted after trimIndent, never interpolated into the literal: a multi-line value
    // interpolated at column 0 would reset the common indent and flatten the whole template.
    return """
        package $packageName;

        import org.bukkit.plugin.java.JavaPlugin;
        import org.junit.jupiter.api.Test;

        import static org.junit.jupiter.api.Assertions.assertTrue;

        $MOCKBUKKIT_NOTE_PLACEHOLDER
        class ${className}Test {
            @Test
            void pluginIsAJavaPlugin() {
                assertTrue(JavaPlugin.class.isAssignableFrom(${className}.class));
            }
        }
    """
        .trimIndent()
        .withMockbukkitNote(paperVersion) + "\n"
  }

  private const val MOCKBUKKIT_NOTE_PLACEHOLDER = "%%MOCKBUKKIT_ABSENT_NOTE%%"

  private fun String.withMockbukkitNote(paperVersion: String): String =
      replace(
          MOCKBUKKIT_NOTE_PLACEHOLDER,
          mockbukkitAbsentNote(paperVersion, indent = "// ").joinToString("\n"),
      )

  /** Kotlin counterpart of [testPluginJava]; same MockBukkit-present / absent split. */
  fun testPluginKt(
      packageName: String,
      className: String,
      paperVersion: String,
      mockbukkit: MockBukkitDependency?,
  ): String {
    if (mockbukkit == null) {
      return testPluginWithoutMockBukkitKt(packageName, className, paperVersion)
    }
    return """
        package $packageName

        import kotlin.test.assertNotNull
        import org.junit.jupiter.api.AfterEach
        import org.junit.jupiter.api.BeforeEach
        import org.junit.jupiter.api.Test
        import org.mockbukkit.mockbukkit.MockBukkit
        import org.mockbukkit.mockbukkit.ServerMock

        class ${className}Test {
          private lateinit var server: ServerMock
          private lateinit var plugin: $className

          @BeforeEach
          fun setUp() {
            server = MockBukkit.mock()
            plugin = MockBukkit.load(${className}::class.java)
          }

          @AfterEach
          fun tearDown() {
            MockBukkit.unmock()
          }

          @Test
          fun pluginLoads() {
            assertNotNull(plugin)
          }
        }
    """
        .trimIndent() + "\n"
  }

  private fun testPluginWithoutMockBukkitKt(
      packageName: String,
      className: String,
      paperVersion: String,
  ): String =
      """
        package $packageName

        import kotlin.test.assertTrue
        import org.bukkit.plugin.java.JavaPlugin
        import org.junit.jupiter.api.Test

        $MOCKBUKKIT_NOTE_PLACEHOLDER
        class ${className}Test {
          @Test
          fun pluginIsAJavaPlugin() {
            assertTrue(JavaPlugin::class.java.isAssignableFrom(${className}::class.java))
          }
        }
    """
          .trimIndent()
          .withMockbukkitNote(paperVersion) + "\n"

  fun paperplaneYml(paperVersion: String, devMode: String, jbr: String) =
      """
        server:
          version: "$paperVersion"
          jvm-args:
            - "-Xmx2G"

          # server.properties. Add any key you need — these are just the common ones.
          # server-port, online-mode and accepts-transfers are forced by PaperPlane.
          properties:
            # Gameplay
            difficulty: "easy"
            gamemode: "survival"
            hardcore: "false"
            pvp: "true"
            allow-flight: "false"
            allow-nether: "true"
            spawn-animals: "true"
            spawn-monsters: "true"
            spawn-npcs: "true"
            spawn-protection: "0"
            enable-command-block: "true"

            # World
            level-name: "world"
            level-seed: ""
            level-type: "flat"
            generate-structures: "false"
            view-distance: "4"
            simulation-distance: "4"

            # Players
            max-players: "2"
            white-list: "false"
            motd: "PaperPlane Dev Server"

            # Resource pack
            resource-pack: ""
            resource-pack-sha1: ""
            require-resource-pack: "false"

          # Sparse overrides merged on top of Paper's config files.
          paper-global: {}
          paper-world-defaults: {}

          # Pre-opped players. Auto-populated as new players join.
          ops: []

          # Players that must never be auto-opped. Takes precedence over `ops`.
          op-banlist: []

        dev:
          mode: $devMode      # hot-reload | blue-green | restart
          jbr: "$jbr"             # auto | on | off | /path/to/jbr
          instant: true       # patch body-only edits into the live server in place
    """
          .trimIndent() + "\n"

  fun gitignore() =
      """
      # Build
      build/
      .gradle/

      # IDE
      .idea/
      *.iml

      # OS
      .DS_Store

      # PaperPlane
      .paperplane/
      """
          .trimIndent() + "\n"

  fun readme(displayName: String) =
      """
        # $displayName

        A Paper plugin scaffolded with [PaperPlane](https://github.com/botshashka/paperplane).

        ## Develop

        ```bash
        ppl dev
        ```

        ## Test

        ```bash
        ./gradlew test
        ```

        ## Build

        ```bash
        ./gradlew build
        ```

        Built jar: `build/libs/`
    """
          .trimIndent() + "\n"

  fun vscodeExtensions() =
      """
      {
        "recommendations": [
          "vscjava.vscode-java-pack",
          "fwcd.kotlin"
        ]
      }
      """
          .trimIndent() + "\n"

  fun vscodeSettings() =
      """
      {
        "editor.formatOnSave": true,
        "java.format.settings.profile": "GoogleStyle"
      }
      """
          .trimIndent() + "\n"
}
