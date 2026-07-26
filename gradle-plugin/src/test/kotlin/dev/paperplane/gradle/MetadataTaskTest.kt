package dev.paperplane.gradle

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class MetadataTaskTest {

  @TempDir lateinit var projectDir: File

  private fun setupProject(buildScript: String, createSource: Boolean = true) {
    File(projectDir, "settings.gradle.kts").writeText("""rootProject.name = "test-plugin"""")
    File(projectDir, "build.gradle.kts").writeText(buildScript)
    if (createSource) {
      val srcDir = File(projectDir, "src/main/java/com/example")
      srcDir.mkdirs()
      File(srcDir, "TestPlugin.java")
          .writeText(
              """
              package com.example;
              public class TestPlugin {}
              """
                  .trimIndent()
          )
    }
  }

  private fun runTask(vararg args: String) =
      GradleRunner.create()
          .withProjectDir(projectDir)
          .withPluginClasspath()
          .withArguments(*args)
          .build()

  private fun readMetadata(): JsonObject {
    val json = File(projectDir, "build/paperplane/metadata.json").readText()
    return JsonParser.parseString(json).asJsonObject
  }

  private val baseBuildScript =
      """
      plugins {
          java
          id("dev.paperplane")
      }
      group = "com.example"
      version = "2.5.0"
      repositories {
          mavenCentral()
          maven("https://repo.papermc.io/repository/maven-public/")
      }
      dependencies {
          compileOnly("io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT")
      }
      paperplane {
          mainClass.set("com.example.TestPlugin")
          pluginName.set("MyPlugin")
      }
      """
          .trimIndent()

  @Test
  fun `metadata contains expected keys`() {
    setupProject(baseBuildScript)
    val result = runTask("ppMetadata")
    assertEquals(TaskOutcome.SUCCESS, result.task(":ppMetadata")?.outcome)

    val metadata = readMetadata()
    assertTrue(metadata.has("jarPath"), "metadata should contain jarPath")
    assertTrue(metadata.has("mainClass"), "metadata should contain mainClass")
    assertTrue(metadata.has("pluginName"), "metadata should contain pluginName")
    assertTrue(metadata.has("version"), "metadata should contain version")
    assertTrue(metadata.has("paperApiVersion"), "metadata should contain paperApiVersion")
  }

  @Test
  fun `metadata includes correct project version`() {
    setupProject(baseBuildScript)
    runTask("ppMetadata")
    val metadata = readMetadata()

    assertEquals("2.5.0", metadata.get("version").asString)
  }

  @Test
  fun `metadata includes correct field values`() {
    setupProject(baseBuildScript)
    runTask("ppMetadata")
    val metadata = readMetadata()

    assertEquals("com.example.TestPlugin", metadata.get("mainClass").asString)
    assertEquals("MyPlugin", metadata.get("pluginName").asString)
    assertEquals("1.21", metadata.get("paperApiVersion").asString)
  }

  @Test
  fun `metadata includes depend softdepend load and apiVersion fields`() {
    setupProject(
        """
        plugins {
            java
            id("dev.paperplane")
        }
        group = "com.example"
        version = "1.0.0"
        repositories {
            mavenCentral()
            maven("https://repo.papermc.io/repository/maven-public/")
        }
        dependencies {
            compileOnly("io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT")
        }
        paperplane {
            mainClass.set("com.example.TestPlugin")
            pluginName.set("MyPlugin")
            depend.set(listOf("WorldGuard", "Vault"))
            softDepend.set(listOf("PlaceholderAPI"))
        }
        """
            .trimIndent()
    )
    runTask("ppMetadata")
    val metadata = readMetadata()

    val depend = metadata.getAsJsonArray("depend").map { it.asString }
    assertEquals(listOf("WorldGuard", "Vault"), depend)
    val softdepend = metadata.getAsJsonArray("softdepend").map { it.asString }
    assertEquals(listOf("PlaceholderAPI"), softdepend)
    assertTrue(metadata.has("loadbefore"), "metadata should contain loadbefore")
    assertEquals("POSTWORLD", metadata.get("load").asString)
    assertEquals("1.21", metadata.get("apiVersion").asString)
  }

  @Test
  fun `a date-scheme paper-api coordinate reaches metadata as the full api-version`() {
    // Every other fixture here declares a 1.x coordinate, so the scheme `ppl create` now scaffolds
    // never travelled the real path into metadata.json. It matters end-to-end: DevSession
    // downloads paperApiVersion verbatim, so a truncated "26.1" is a 404 from Fill, not a loose
    // floor.
    // No sources, so compileJava is NO-SOURCE and never resolves the coordinate: paper-api 26.x
    // targets JVM 25 and this repo's toolchain is 21, and the api-version is read from the
    // *declared* dependency anyway.
    setupProject(
        baseBuildScript.replace(
            "io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT",
            "io.papermc.paper:paper-api:26.1.2.build.+",
        ),
        createSource = false,
    )
    runTask("ppMetadata")

    assertEquals("26.1.2", readMetadata().get("paperApiVersion").asString)
  }

  @Test
  fun `metadata depend defaults to empty list when not set`() {
    setupProject(baseBuildScript)
    runTask("ppMetadata")
    val metadata = readMetadata()

    assertEquals(0, metadata.getAsJsonArray("depend").size())
    assertEquals(0, metadata.getAsJsonArray("softdepend").size())
  }

  @Test
  fun `pluginName defaults to project name when not explicitly set`() {
    setupProject(
        """
        plugins {
            java
            id("dev.paperplane")
        }
        group = "com.example"
        version = "1.0.0"
        repositories {
            mavenCentral()
            maven("https://repo.papermc.io/repository/maven-public/")
        }
        paperplane {
            mainClass.set("com.example.TestPlugin")
        }
        """
            .trimIndent()
    )
    runTask("ppMetadata")
    val metadata = readMetadata()

    assertEquals("test-plugin", metadata.get("pluginName").asString)
  }
}
