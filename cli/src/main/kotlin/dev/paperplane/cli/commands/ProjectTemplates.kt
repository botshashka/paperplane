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
   * [stable] is false for pre-releases, which changes what test dependencies are emitted; see
   * [buildDependenciesBlock].
   */
  fun buildGradle(
      className: String,
      packageName: String,
      author: String,
      paperVersion: String,
      isKotlin: Boolean,
      javaRelease: Int = Versions.minimumJava(paperVersion),
      stable: Boolean = true,
  ): String {
    val plugins = buildPluginsBlock(isKotlin)
    val kotlinBlock = buildKotlinToolchainBlock(isKotlin, javaRelease)
    val spotlessBlock = buildSpotlessBlock(isKotlin)
    val deps = buildDependenciesBlock(paperVersion, isKotlin, stable)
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

  private fun buildKotlinToolchainBlock(isKotlin: Boolean, javaRelease: Int): String =
      if (isKotlin) "\n\n        kotlin {\n            jvmToolchain($javaRelease)\n        }"
      else ""

  private fun buildSpotlessBlock(isKotlin: Boolean): String =
      if (!isKotlin) ""
      else
          buildString {
            append("\n\n        spotless {")
            append("\n            kotlin {")
            append("\n                target(\"src/**/*.kt\")")
            append("\n                ktfmt()")
            append("\n            }")
            append("\n            kotlinGradle {")
            append("\n                target(\"*.gradle.kts\")")
            append("\n                ktfmt()")
            append("\n            }")
            append("\n        }")
          }

  /**
   * MockBukkit is emitted only for [stable] Paper versions.
   *
   * MockBukkit publishes one artifact per api-version and does not backfill, so it has no artifact
   * for a version still on the beta channel. Emitting `mockbukkit-v26.2` would scaffold a project
   * whose test compilation cannot resolve — turning "target the next Paper" into a broken build.
   * The comment goes into the generated file so the omission reads as deliberate.
   */
  private fun buildDependenciesBlock(
      paperVersion: String,
      isKotlin: Boolean,
      stable: Boolean,
  ): String {
    val paperApi = "io.papermc.paper:paper-api:${Versions.paperApiCoordinate(paperVersion)}"
    return buildList {
          if (isKotlin) add("    implementation(kotlin(\"stdlib\"))")
          add("    compileOnly(\"$paperApi\")")
          add("")
          add("    testImplementation(\"$paperApi\")")
          if (stable) {
            add(
                "    testImplementation(\"org.mockbukkit.mockbukkit:" +
                    "${Versions.mockbukkitArtifact(paperVersion)}:" +
                    "${Versions.mockbukkitVersion(paperVersion)}\")"
            )
          } else {
            add("    // MockBukkit has no release for Paper $paperVersion yet — it publishes one")
            add("    // artifact per api-version and does not backfill pre-releases. Add")
            add("    // \"org.mockbukkit.mockbukkit:mockbukkit-v$paperVersion\" once it ships.")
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
    return """
        plugins {
        $plugins
        }

        group = "$packageName"
        version = "1.0.0"

        java {
            toolchain {
                languageVersion.set(JavaLanguageVersion.of($javaRelease))
            }
        }$kotlinBlock$spotlessBlock

        repositories {
            mavenCentral()
            maven("https://repo.papermc.io/repository/maven-public/")
        }

        dependencies {
        $deps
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
        .trimIndent() + "\n"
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

  fun mainPluginKt(packageName: String, className: String, displayName: String) =
      """
        package $packageName

        import org.bukkit.plugin.java.JavaPlugin

        class $className : JavaPlugin() {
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

  fun testPluginJava(packageName: String, className: String) =
      """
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

  fun testPluginKt(packageName: String, className: String) =
      """
        package $packageName

        import org.junit.jupiter.api.AfterEach
        import org.junit.jupiter.api.BeforeEach
        import org.junit.jupiter.api.Test
        import org.mockbukkit.mockbukkit.MockBukkit
        import org.mockbukkit.mockbukkit.ServerMock
        import kotlin.test.assertNotNull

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
