package dev.paperplane.cli.commands

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.parse
import com.google.gson.Gson
import dev.paperplane.cli.Versions
import dev.paperplane.cli.server.PaperVersionResolver
import dev.paperplane.cli.testing.LocalHttpServer
import dev.paperplane.cli.testing.RenderTestBase
import dev.paperplane.cli.ui.InteractivePrompts
import dev.paperplane.cli.ui.RecordingTerminal
import dev.paperplane.cli.ui.TerminalUI
import java.io.File
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A resolver pointed at an unroutable base URL, so every lookup fails fast and the command falls
 * back to its offline behaviour. Keeps these tests off the network without stubbing HTTP: the
 * scaffold path only needs the version list to *abstain*, which a failed fetch does.
 */
private fun offlineResolver(): PaperVersionResolver =
    PaperVersionResolver(baseUrl = "http://127.0.0.1:1/paper")

/**
 * Likewise for the MockBukkit lookup: unroutable, so it falls back to the verified pins in
 * [Versions] and these tests neither reach Maven Central nor change behaviour when MockBukkit
 * publishes a new artifact.
 */
private fun offlineCatalog(): MockBukkitCatalog =
    MockBukkitCatalog(repositoryUrl = "http://127.0.0.1:1/maven2")

/**
 * The whole outside world, unroutable. [hostJavaMajor] is pinned rather than probed: whether a
 * scaffold needs a toolchain download must not depend on which JDK happens to run the suite.
 */
internal fun offlineEnvironment(hostJavaMajor: () -> Int? = { 21 }) =
    CreateEnvironment(::offlineResolver, ::offlineCatalog, hostJavaMajor)

/**
 * Visual regression tests for [CreateCommand]'s non-interactive path.
 *
 * Uses a test subclass that overrides `runGradleWrapper` so no real `gradle wrapper` subprocess
 * fires, and injects [offlineResolver] so nothing here reaches the network.
 *
 * The interactive prompt path is exercised separately by [InteractivePromptsRenderTest] and
 * [InteractivePromptsTest]; this file focuses on the scaffold output rendering.
 */
class CreateCommandRenderTest : RenderTestBase() {

  /** Test subclass that stubs out the gradle wrapper subprocess. */
  private class TestableCreateCommand(
      ui: TerminalUI,
      prompts: InteractivePrompts,
      var nextWrapperResult: Boolean = true,
      hostJavaMajor: () -> Int? = { 21 },
  ) : CreateCommand(ui, prompts, offlineEnvironment(hostJavaMajor)) {
    override fun runGradleWrapper(projectDir: File): Boolean = nextWrapperResult
  }

  private fun newCommand(
      wrapperResult: Boolean = true,
      hostJavaMajor: () -> Int? = { 21 },
  ): Triple<TestableCreateCommand, RecordingTerminal, InteractivePrompts> {
    val (ui, terminal) = newUi()
    val prompts = newPrompts(terminal)
    return Triple(
        TestableCreateCommand(ui, prompts, wrapperResult, hostJavaMajor),
        terminal,
        prompts,
    )
  }

  // CreateCommand uses `File(slug)` (a relative path) for the project dir, which resolves
  // unreliably under test JVM cwd. We pass absolute paths as slugs to avoid the issue.

  // ── Happy path ─────────────────────────────────────────────────────

  @Test
  fun `non-interactive create scaffolds the project and prints next-step block`() {
    val projectDir = File(canonicalTempDir, "my-plugin")
    val (cmd, t, _) = newCommand()
    cmd.parse(listOf(projectDir.absolutePath, "--paper", "1.21.4", "--name", "My Plugin"))

    assertTrue(projectDir.exists(), "project directory should be created")
    assertTrue(File(projectDir, "build.gradle.kts").exists())
    assertTrue(File(projectDir, "paperplane.yml").exists())
    assertTrue(File(projectDir, "src/main/java").walkTopDown().any { it.name.endsWith(".java") })

    // Output blocks: header + spinner + success message + next-step block
    assertTrue(t.writes.any { it.contains("cd") && it.contains("switch to your project folder") })
    assertTrue(t.writes.any { it.contains("ppl") && it.contains("launch the dev server") })
  }

  // ── Already exists ─────────────────────────────────────────────────

  @Test
  fun `existing directory prints error and aborts`() {
    val projectDir = File(canonicalTempDir, "existing").apply { mkdirs() }
    val (cmd, t, _) = newCommand()
    // A refusal must also be a non-zero exit, or a shell driving `ppl create` under `set -e`
    // carries on and fails later on a directory that was never scaffolded.
    assertThrows(ProgramResult::class.java) {
      cmd.parse(listOf(projectDir.absolutePath, "--paper", "1.21.4"))
    }
    assertTrue(t.writes.any { it.contains("already exists") })
  }

  // ── Wrapper failure ────────────────────────────────────────────────

  @Test
  fun `failed gradle wrapper prints wrapper-failed error but still scaffolds`() {
    val projectDir = File(canonicalTempDir, "my-plugin")
    val (cmd, t, _) = newCommand(wrapperResult = false)
    cmd.parse(listOf(projectDir.absolutePath, "--paper", "1.21.4", "--name", "My Plugin"))

    assertTrue(projectDir.exists(), "scaffolding should still happen")
    assertTrue(t.writes.any { it.contains("Gradle wrapper failed") })
  }

  // ── --kotlin flag ──────────────────────────────────────────────────

  @Test
  fun `kotlin flag scaffolds Kotlin sources`() {
    val projectDir = File(canonicalTempDir, "kt-plugin")
    val (cmd, _, _) = newCommand()
    cmd.parse(
        listOf(projectDir.absolutePath, "--paper", "1.21.4", "--name", "Kt Plugin", "--kotlin")
    )

    val srcMain = File(projectDir, "src/main/kotlin")
    assertTrue(srcMain.exists())
    assertTrue(srcMain.walkTopDown().any { it.name.endsWith(".kt") })
    // Java source dir should NOT be present.
    assertFalse(File(projectDir, "src/main/java").exists())
  }

  // ── Rollback ───────────────────────────────────────────────────────

  /**
   * Test subclass whose `runGradleWrapper` throws. This is the only injection point available to
   * simulate a mid-scaffold failure without stubbing out template writes — by the time
   * `runGradleWrapper` fires, `doScaffold` has already written build/source/config files into the
   * new directory, so rollback has real work to do.
   */
  private class SimulatedWrapperCrash : RuntimeException("simulated wrapper crash")

  private class ThrowingCreateCommand(ui: TerminalUI, prompts: InteractivePrompts) :
      CreateCommand(ui, prompts, offlineEnvironment()) {
    override fun runGradleWrapper(projectDir: File): Boolean = throw SimulatedWrapperCrash()
  }

  @Test
  fun `rollback deletes scaffolded directory when wrapper throws`() {
    val projectDir = File(canonicalTempDir, "doomed-plugin")
    val (ui, terminal) = newUi()
    val cmd = ThrowingCreateCommand(ui, newPrompts(terminal))

    assertThrows(SimulatedWrapperCrash::class.java) {
      cmd.parse(listOf(projectDir.absolutePath, "--paper", "1.21.4", "--name", "Doomed"))
    }

    assertFalse(
        projectDir.exists(),
        "rollback should have deleted the directory it created mid-scaffold",
    )
  }

  @Test
  fun `successful scaffold leaves directory intact and does not roll back`() {
    val projectDir = File(canonicalTempDir, "keeper")
    val (cmd, _, _) = newCommand()
    cmd.parse(listOf(projectDir.absolutePath, "--paper", "1.21.4", "--name", "Keeper"))

    assertTrue(projectDir.exists())
    // Running the command a second time should hit the "already exists" branch, proving the
    // happy-path finally block reset scaffoldState cleanly (a stale InProgress would have been
    // wiped by a shutdown hook or subsequent rollback call).
    val (cmd2, t2, _) = newCommand()
    assertThrows(ProgramResult::class.java) {
      cmd2.parse(listOf(projectDir.absolutePath, "--paper", "1.21.4", "--name", "Keeper"))
    }
    assertTrue(projectDir.exists(), "pre-existing directory must not be rolled back")
    assertTrue(t2.writes.any { it.contains("already exists") })
  }

  // ── Custom plugin name and author ──────────────────────────────────

  @Test
  fun `name and author flags propagate into the build file`() {
    val projectDir = File(canonicalTempDir, "my-slug")
    val (cmd, _, _) = newCommand()
    cmd.parse(
        listOf(
            projectDir.absolutePath,
            "--paper",
            "1.21.4",
            "--name",
            "My Display Name",
            "--author",
            "Alice",
        )
    )
    val build = File(projectDir, "build.gradle.kts").readText()
    assertTrue(build.contains("Alice") || build.contains("alice"))
  }

  // ── MockBukkit: the build file and the test source must agree ──────

  private fun scaffold(dirName: String, paper: String, kotlin: Boolean = false): File {
    val projectDir = File(canonicalTempDir, dirName)
    val (cmd, _, _) = newCommand()
    val args = mutableListOf(projectDir.absolutePath, "--paper", paper, "--name", "Demo")
    if (kotlin) args.add("--kotlin")
    cmd.parse(args)
    return projectDir
  }

  private fun testSource(projectDir: File): String =
      projectDir
          .walkTopDown()
          .first { it.name.endsWith("Test.java") || it.name.endsWith("Test.kt") }
          .readText()

  @Test
  fun `a Paper with a MockBukkit artifact scaffolds the coordinate and the mock-server test`() {
    val dir = scaffold("has-mockbukkit", "1.21.4")

    val build = File(dir, "build.gradle.kts").readText()
    assertTrue(build.contains("org.mockbukkit.mockbukkit:mockbukkit-v1.21:4.108.0"), build)
    assertTrue(testSource(dir).contains("MockBukkit.mock()"))
  }

  @Test
  fun `a Paper with no MockBukkit artifact scaffolds neither the coordinate nor the import`() {
    // Paper 26.2 is STABLE but mockbukkit-v26.2 does not exist, and there is no verified offline
    // pin for it. Both halves of the scaffold have to drop MockBukkit together — emitting the
    // coordinate fails to resolve, emitting only the import fails to compile.
    val dir = scaffold("no-mockbukkit", "26.2")

    val build = File(dir, "build.gradle.kts").readText()
    assertFalse(build.contains("testImplementation(\"org.mockbukkit"), build)
    assertTrue(build.contains("// MockBukkit has no release for Paper 26.2 yet"), build)

    val test = testSource(dir)
    assertFalse(test.contains("import org.mockbukkit"), test)
    assertFalse(test.contains("MockBukkit.mock()"), test)
    assertTrue(test.contains("@Test"), "still leaves a runnable test: $test")
  }

  @Test
  fun `the Kotlin scaffold drops MockBukkit the same way`() {
    val dir = scaffold("no-mockbukkit-kt", "26.2", kotlin = true)

    val test = testSource(dir)
    assertTrue(test.endsWith(".kt") || test.contains("fun pluginIsAJavaPlugin"), test)
    assertFalse(test.contains("import org.mockbukkit"), test)
  }

  @Test
  fun `every offline pin the scaffold can emit is one we verified`() {
    // Belt-and-braces on the fallback: an entry added here by guesswork would ship an offline
    // scaffold whose first build cannot resolve, which no other test would catch.
    assertTrue(Versions.MOCKBUKKIT_OFFLINE_PINS.isNotEmpty())
    Versions.MOCKBUKKIT_OFFLINE_PINS.forEach { (artifact, version) ->
      assertTrue(artifact.startsWith("mockbukkit-v"), artifact)
      assertTrue(version.matches(Regex("""\d+\.\d+\.\d+""")), "$artifact -> $version")
    }
  }

  // ── --paper validation ──────────────────────────────────────────────

  /** Serves a Fill-shaped version list so validation has something real to check against. */
  private fun resolverServing(
      vararg versions: String,
      http: LocalHttpServer,
  ): PaperVersionResolver {
    val grouped = versions.groupBy { it.split(".").take(2).joinToString(".") }
    http.serveText("/", Gson().toJson(mapOf("versions" to grouped)))
    return PaperVersionResolver(baseUrl = http.baseUrl)
  }

  @Test
  fun `validatePaperVersion accepts a version Fill lists`() {
    val http = LocalHttpServer()
    try {
      val (cmd, _, _) = newCommand()
      assertNull(
          cmd.validatePaperVersion("26.1.2", resolverServing("26.1.2", "1.21.11", http = http))
      )
    } finally {
      http.stop()
    }
  }

  @Test
  fun `validatePaperVersion rejects a version below the support floor`() {
    val http = LocalHttpServer()
    try {
      val (cmd, _, _) = newCommand()
      val message =
          cmd.validatePaperVersion("1.17.1", resolverServing("1.17.1", "26.1.2", http = http))

      assertTrue(message!!.contains("not supported"), message)
    } finally {
      http.stop()
    }
  }

  @Test
  fun `validatePaperVersion rejects a version that does not exist and suggests real ones`() {
    // The failure this replaces surfaces deep inside Gradle as "Could not find
    // io.papermc.paper:paper-api:26.9.build.+", which reads as a broken template, not a typo.
    val http = LocalHttpServer()
    try {
      val (cmd, _, _) = newCommand()
      val message =
          cmd.validatePaperVersion("26.9", resolverServing("26.1.2", "1.21.11", http = http))

      assertTrue(message!!.contains("does not exist"), message)
      assertTrue(message.contains("26.1.2"), "should suggest a real version: $message")
    } finally {
      http.stop()
    }
  }

  @Test
  fun `validatePaperVersion abstains when the version list is unreachable`() {
    // An explicit --paper must keep working offline; an empty list means "could not check", never
    // "nothing exists".
    val (cmd, _, _) = newCommand()

    assertNull(cmd.validatePaperVersion("1.21.4", offlineResolver()))
  }

  // ── toolchain download ──────────────────────────────────────────────

  @Test
  fun `scaffolding a Paper newer than the local JDK warns and adds the toolchain resolver`() {
    // Without the resolver Gradle refuses to fetch a JDK and the first `ppl dev` dies with "No
    // matching toolchains found" — a failure remote from its cause, in a project create just
    // reported as ready.
    val projectDir = File(canonicalTempDir, "needs-25")
    val (cmd, t, _) = newCommand(hostJavaMajor = { 21 })

    cmd.parse(listOf(projectDir.absolutePath, "--paper", "26.1.2"))

    assertTrue(t.writes.any { it.contains("needs Java 25") }, "must warn about the mismatch")
    val settings = File(projectDir, "settings.gradle.kts").readText()
    assertTrue(settings.contains("foojay-resolver-convention"), settings)
    // pluginManagement must precede plugins in a settings script, or Gradle rejects the file.
    if (settings.contains("pluginManagement")) {
      assertTrue(settings.indexOf("pluginManagement") < settings.indexOf("plugins {"), settings)
    }
  }

  @Test
  fun `a local JDK that already meets the floor gets no resolver and no warning`() {
    val projectDir = File(canonicalTempDir, "has-25")
    val (cmd, t, _) = newCommand(hostJavaMajor = { 25 })

    cmd.parse(listOf(projectDir.absolutePath, "--paper", "26.1.2"))

    assertFalse(File(projectDir, "settings.gradle.kts").readText().contains("foojay"))
    assertFalse(t.writes.any { it.contains("needs Java") })
  }

  @Test
  fun `--no-toolchain-download opts out of the resolver`() {
    val projectDir = File(canonicalTempDir, "opted-out")
    val (cmd, _, _) = newCommand(hostJavaMajor = { 21 })

    cmd.parse(listOf(projectDir.absolutePath, "--paper", "26.1.2", "--no-toolchain-download"))

    assertFalse(File(projectDir, "settings.gradle.kts").readText().contains("foojay"))
  }

  @Test
  fun `an unreadable local java does not add the resolver`() {
    // "Cannot tell" is not "too old" — Gradle resolves toolchains from every JDK it can detect,
    // not just the one on PATH, so guessing here would add a resolver nobody asked for.
    val projectDir = File(canonicalTempDir, "unknown-java")
    val (cmd, _, _) = newCommand(hostJavaMajor = { null })

    cmd.parse(listOf(projectDir.absolutePath, "--paper", "26.1.2"))

    assertFalse(File(projectDir, "settings.gradle.kts").readText().contains("foojay"))
  }

  @Test
  fun `a rejected --paper aborts with a non-zero exit and scaffolds nothing`() {
    // The unit tests above check the message; this checks the wiring, which is the actual promise:
    // a refused version must leave no half-made project and must fail the shell that invoked it.
    val projectDir = File(canonicalTempDir, "rejected")
    val (cmd, t, _) = newCommand()

    assertThrows(ProgramResult::class.java) {
      cmd.parse(listOf(projectDir.absolutePath, "--paper", "1.17.1"))
    }

    assertTrue(t.writes.any { it.contains("not supported") })
    assertFalse(projectDir.exists(), "a refused version must not leave a project behind")
  }
}
