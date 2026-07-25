package dev.paperplane.cli.commands

import com.github.ajalt.clikt.core.parse
import com.google.gson.Gson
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
  ) : CreateCommand(ui, prompts, ::offlineResolver) {
    override fun runGradleWrapper(projectDir: File): Boolean = nextWrapperResult
  }

  private fun newCommand(
      wrapperResult: Boolean = true
  ): Triple<TestableCreateCommand, RecordingTerminal, InteractivePrompts> {
    val (ui, terminal) = newUi()
    val prompts = newPrompts(terminal)
    return Triple(TestableCreateCommand(ui, prompts, wrapperResult), terminal, prompts)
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
    cmd.parse(listOf(projectDir.absolutePath, "--paper", "1.21.4"))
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
      CreateCommand(ui, prompts, ::offlineResolver) {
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
    cmd2.parse(listOf(projectDir.absolutePath, "--paper", "1.21.4", "--name", "Keeper"))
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
}
