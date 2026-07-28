package dev.paperplane.cli.commands

import com.github.ajalt.clikt.core.parse
import dev.paperplane.cli.server.PaperVersionResolver
import dev.paperplane.cli.testing.LocalHttpServer
import dev.paperplane.cli.ui.FakeReader
import dev.paperplane.cli.ui.InteractivePrompts
import dev.paperplane.cli.ui.RecordingTerminal
import dev.paperplane.cli.ui.TerminalUI
import java.io.File
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * `ppl create` with no positional name — the wizard.
 *
 * Nothing else constructs a [CreateCommand] without one, so without this file the entire
 * interactive path is unexecuted: the version picker's "(latest)" labelling and default, the chosen
 * version's Java floor reaching the scaffold, and both arms of the toolchain-download offer.
 *
 * Driven by a scripted keystroke queue rather than by stubbing the prompts, so the real
 * [InteractivePrompts] loop runs — `\r` is Enter, which commits a prompt's default and a select's
 * current row. The version list comes from a loopback Fill, because the picker's whole job is to
 * classify what Fill returned.
 */
class CreateCommandInteractiveTest {

  @TempDir lateinit var workDir: File

  private lateinit var fill: LocalHttpServer

  private var originalStdin: java.io.InputStream? = null

  @BeforeEach
  fun setUp() {
    fill = LocalHttpServer()
    originalStdin = System.`in`
  }

  /**
   * `confirm` reads System.in rather than the terminal's reader, so the toolchain offer needs its
   * own script. EOF there answers "no", which is why the accept case has to say so explicitly.
   */
  private fun stubStdin(answer: String) {
    System.setIn(java.io.ByteArrayInputStream(answer.toByteArray()))
  }

  @AfterEach
  fun tearDown() {
    originalStdin?.let { System.setIn(it) }
    fill.stop()
  }

  private fun serveVersions(vararg versions: String) =
      fill.serveText(
          "/paper",
          """{"versions":{"line":[${versions.joinToString(",") { "\"$it\"" }}]}}""",
      )

  private fun serveChannel(version: String, channel: String) =
      fill.serveText("/paper/versions/$version/builds/latest", """{"channel":"$channel"}""")

  private fun serveDetail(version: String, minimumJava: Int) =
      fill.serveText(
          "/paper/versions/$version",
          """{"version":{"support":{"status":"SUPPORTED"},
             "java":{"version":{"minimum":$minimumJava}}}}"""
              .trimIndent(),
      )

  /** Test subclass that keeps the real wizard but never shells out to `gradle wrapper`. */
  private class TestableCreateCommand(
      ui: TerminalUI,
      prompts: InteractivePrompts,
      env: CreateEnvironment,
  ) : CreateCommand(ui, prompts, env) {
    override fun runGradleWrapper(projectDir: File): Boolean = true
  }

  private class Session(
      val command: TestableCreateCommand,
      val terminal: RecordingTerminal,
      val workDir: File,
  ) {
    /** The scaffolded project directory, whatever slug the wizard derived. */
    fun projectDir(slug: String) = File(workDir, slug)
  }

  /**
   * A wizard driven by [keys], with [hostJavaMajor] as the local JVM. The default script answers
   * every prompt with Enter after typing the plugin name — enough Enters that an *extra* prompt
   * appearing (the bug in the `--no-toolchain-download` case) still has input to consume, so a test
   * fails on what was written rather than on a starved reader.
   */
  private fun session(
      pluginName: String = "wizard plugin",
      hostJavaMajor: Int? = 21,
      extraKeys: List<Int> = emptyList(),
  ): Session {
    val keys = ("$pluginName\r".map { it.code }) + List(24) { '\r'.code } + extraKeys
    val terminal = RecordingTerminal(isTty = true, scriptedReader = FakeReader(keys))
    val ui = TerminalUI(terminal)
    val env =
        CreateEnvironment(
            newResolver = { PaperVersionResolver(baseUrl = "${fill.baseUrl}/paper") },
            newMockBukkitCatalog = { MockBukkitCatalog(repositoryUrl = "http://127.0.0.1:1/m2") },
            hostJavaMajor = { hostJavaMajor },
            workingDir = workDir,
        )
    return Session(TestableCreateCommand(ui, InteractivePrompts(terminal), env), terminal, workDir)
  }

  private fun Session.paperplaneVersion(slug: String): String =
      File(projectDir(slug), "paperplane.yml")
          .readLines()
          .first { it.trim().startsWith("version:") }
          .substringAfter(':')
          .trim()
          .trim('"')

  // ── the picker ────────────────────────────────────────────────────

  @Test
  fun `the picker lands on the newest stable release, not the newest build`() {
    // The regression this file exists for: a run of betas at the head of the list must not make
    // Enter scaffold a pre-release. 26.2 is newer, and offered — but 26.1.2 is the release.
    serveVersions("26.2", "26.1.2")
    serveChannel("26.2", "BETA")
    serveChannel("26.1.2", "STABLE")
    serveDetail("26.2", 25)
    serveDetail("26.1.2", 25)
    val session = session()

    session.command.parse(emptyList())

    assertEquals("26.1.2", session.paperplaneVersion("wizard-plugin"))
    // The picker's rows are partial writes, so they land in `raw` rather than in `writes`.
    assertTrue(
        session.terminal.raw.contains("26.1.2 (latest)"),
        "the newest stable build is the one labelled latest",
    )
    assertTrue(session.terminal.raw.contains("26.2 (pre-release)"))
  }

  @Test
  fun `with nothing stable to confirm, no pre-release is labelled latest`() {
    // Reachable whenever a run of pre-releases heads the list: resolveChoices returns a non-empty,
    // entirely non-stable list, so the fallback entry is never reached. Calling the first of those
    // "(latest)" tells the developer the picker verified something it did not.
    serveVersions("26.2", "26.1.2")
    serveChannel("26.2", "BETA")
    serveChannel("26.1.2", "BETA")
    val session = session()

    session.command.parse(emptyList())

    assertTrue(session.terminal.raw.contains("26.2 (pre-release)"), "the rows must have rendered")
    assertFalse(
        session.terminal.raw.contains("(latest)"),
        "nothing was confirmed stable, so nothing may claim to be the latest release",
    )
    assertTrue(
        session.terminal.writes.any { it.contains("No stable Paper release could be confirmed") },
        "the picker must say so rather than leave the developer to infer it",
    )
  }

  // ── the toolchain offer ───────────────────────────────────────────

  @Test
  fun `an outdated local JDK is offered a Gradle-managed one, and taking it writes the resolver`() {
    serveVersions("26.1.2")
    serveChannel("26.1.2", "STABLE")
    serveDetail("26.1.2", 25)
    stubStdin("y\n")
    val session = session(hostJavaMajor = 21)

    session.command.parse(emptyList())

    assertTrue(
        session.terminal.writes.any { it.contains("needs Java 25") },
        "the mismatch must be stated before it is offered: ${session.terminal.writes}",
    )
    val settings = File(session.projectDir("wizard-plugin"), "settings.gradle.kts").readText()
    assertTrue(settings.contains("foojay"), "confirming the offer must add the resolver")
  }

  @Test
  fun `--no-toolchain-download is honoured on the interactive path too`() {
    // The flag was read only on the non-interactive branch, so the wizard asked anyway — with
    // `default = true`, which meant Enter wrote the very resolver the user had opted out of.
    serveVersions("26.1.2")
    serveChannel("26.1.2", "STABLE")
    serveDetail("26.1.2", 25)
    // Answer "yes" on stdin: if the question is asked despite the flag, it is answered in the
    // affirmative and the resolver lands in the file. Leaving stdin at EOF would make this pass
    // whether or not the guard exists, since EOF also answers "no".
    stubStdin("y\n")
    val session = session(hostJavaMajor = 21)

    session.command.parse(listOf("--no-toolchain-download"))

    val settings = File(session.projectDir("wizard-plugin"), "settings.gradle.kts").readText()
    assertFalse(settings.contains("foojay"), "the flag already answered the question")
    // confirm() writes its line partially, so it shows up in raw rather than in writes.
    assertFalse(session.terminal.raw.contains("Let Gradle download"), "and it must not be asked")
  }

  @Test
  fun `a local JDK that already meets the floor is never offered a download`() {
    serveVersions("26.1.2")
    serveChannel("26.1.2", "STABLE")
    serveDetail("26.1.2", 25)
    val session = session(hostJavaMajor = 25)

    session.command.parse(emptyList())

    val settings = File(session.projectDir("wizard-plugin"), "settings.gradle.kts").readText()
    assertFalse(settings.contains("foojay"))
    assertFalse(session.terminal.raw.contains("Let Gradle download"))
  }

  @Test
  fun `an unreadable local JDK is left alone rather than guessed at`() {
    serveVersions("26.1.2")
    serveChannel("26.1.2", "STABLE")
    serveDetail("26.1.2", 25)
    val session = session(hostJavaMajor = null)

    session.command.parse(emptyList())

    assertFalse(
        File(session.projectDir("wizard-plugin"), "settings.gradle.kts").readText().contains("fooj")
    )
  }

  // ── the chosen version reaches the scaffold ───────────────────────

  @Test
  fun `the chosen version's own Java floor reaches the generated build file`() {
    // Fill states the floor; the scaffold must compile against it rather than against a table
    // baked into this build of PaperPlane.
    serveVersions("26.1.2")
    serveChannel("26.1.2", "STABLE")
    serveDetail("26.1.2", 25)
    val session = session(hostJavaMajor = 25)

    session.command.parse(emptyList())

    val build = File(session.projectDir("wizard-plugin"), "build.gradle.kts").readText()
    assertTrue(build.contains("JavaLanguageVersion.of(25)"), build.take(600))
  }
}
