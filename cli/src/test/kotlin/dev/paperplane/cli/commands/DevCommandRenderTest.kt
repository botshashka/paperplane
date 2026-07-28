package dev.paperplane.cli.commands

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.parse
import dev.paperplane.cli.devserver.StartupRejectedException
import dev.paperplane.cli.testing.RenderTestBase
import dev.paperplane.cli.ui.InteractivePrompts
import dev.paperplane.cli.ui.RecordingTerminal
import dev.paperplane.cli.ui.TerminalUI
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * How `ppl dev` reports a startup condition the user has to fix.
 *
 * Nothing covered this: the rejection is thrown from deep inside the session, and the command's
 * catch is the only thing standing between a written-for-the-user message and Clikt printing a raw
 * stack trace over it.
 */
class DevCommandRenderTest : RenderTestBase() {

  /**
   * A `dev` command whose session work is replaced by [body]. The real `runInternal` loads config,
   * builds, downloads Paper and starts a server — none of which this file is about; what it is
   * about is which throwables the command translates and which it lets through.
   */
  private class StubbedDevCommand(
      ui: TerminalUI,
      prompts: InteractivePrompts,
      private val body: () -> Unit,
  ) : DevCommand(ui, prompts) {
    override fun runInternal() = body()
  }

  private fun newCommand(body: () -> Unit): Pair<StubbedDevCommand, RecordingTerminal> {
    val (ui, terminal) = newUi()
    return StubbedDevCommand(ui, newPrompts(terminal), body) to terminal
  }

  @Test
  fun `a startup rejection is rendered as its own message and exits non-zero`() {
    val message = "Paper 1.17 is not supported by PaperPlane, which requires Paper 1.18 or newer."
    val (cmd, terminal) = newCommand { throw StartupRejectedException(message) }

    // Non-zero matters: a shell running `ppl dev` under `set -e` must not carry on as though the
    // dev server came up.
    val result = assertThrows(ProgramResult::class.java) { cmd.parse(emptyList()) }

    assertEquals(1, result.statusCode)
    assertTrue(terminal.writes.any { it.contains(message) }, "${terminal.writes}")
  }

  @Test
  fun `an unrelated IllegalArgumentException is not dressed up as a startup rejection`() {
    // The catch used to be on IllegalArgumentException, which wraps the whole session — config
    // load, build, Paper download, proxy start, watch loop. A malformed download URL surfaced as
    // a bare "✗ Illegal character in path at index 42", with no stack trace and no indication it
    // was a download problem rather than a rejected config.
    val (cmd, terminal) =
        newCommand { throw IllegalArgumentException("Illegal character in path at index 42") }

    assertThrows(IllegalArgumentException::class.java) { cmd.parse(emptyList()) }

    assertFalse(
        terminal.writes.any { it.contains("Illegal character in path") },
        "an internal failure must reach the top with its stack trace, not be rendered as advice",
    )
  }
}
