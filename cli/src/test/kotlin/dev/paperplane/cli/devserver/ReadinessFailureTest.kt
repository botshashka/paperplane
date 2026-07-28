package dev.paperplane.cli.devserver

import dev.paperplane.cli.server.PaperServerManager.ReadinessOutcome
import dev.paperplane.cli.server.VelocityManager.ProxyReadiness
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The two shapes a readiness failure is rendered in, asserted directly rather than only through the
 * modes that emit them.
 */
class ReadinessFailureTest {

  @Test
  fun `the broadcast carries the headline as well as the cause`() {
    // The in-game broadcast has no ✗ line above it to supply context, so dropping the headline
    // leaves players reading a bare clause. Both call-site tests only assert `contains(cause)`,
    // which stays green if the headline goes.
    assertEquals(
        "Server failed to start: ${ReadinessOutcome.ReadyTimedOut.description}",
        ReadinessOutcome.ReadyTimedOut.asBroadcast("Server failed to start"),
    )
    assertEquals(
        "Proxy failed to start: ${ProxyReadiness.Died.description}",
        ProxyReadiness.Died.asBroadcast("Proxy failed to start"),
    )
  }

  @Test
  fun `isReady is true for exactly one state on each side`() {
    // Replaces seven `=== Ready` identity checks across the modes, which quietly stop being
    // correct the day a Ready gains state and becomes a class.
    assertTrue(ReadinessOutcome.Ready.isReady)
    assertTrue(ProxyReadiness.Ready.isReady)

    val serverFailures =
        listOf(
            ReadinessOutcome.NotStarted,
            ReadinessOutcome.DiedWhileDialing,
            ReadinessOutcome.DialTimedOut,
            ReadinessOutcome.DiedBeforeReady,
            ReadinessOutcome.DisconnectedBeforeReady,
            ReadinessOutcome.ReadyTimedOut,
            ReadinessOutcome.CompanionFailed("boom"),
        )
    assertFalse(serverFailures.any { it.isReady })
    assertFalse(
        listOf(ProxyReadiness.NotStarted, ProxyReadiness.Died, ProxyReadiness.TimedOut).any {
          it.isReady
        }
    )
  }

  @Test
  fun `every state describes itself in a sentence an error message can use as-is`() {
    // The descriptions are pasted straight under a headline, so an empty or capitalised one would
    // render as a broken line rather than a continuation.
    val all =
        listOf<dev.paperplane.cli.server.Readiness>(
            ReadinessOutcome.Ready,
            ReadinessOutcome.NotStarted,
            ReadinessOutcome.DiedWhileDialing,
            ReadinessOutcome.DialTimedOut,
            ReadinessOutcome.DiedBeforeReady,
            ReadinessOutcome.DisconnectedBeforeReady,
            ReadinessOutcome.ReadyTimedOut,
            ReadinessOutcome.CompanionFailed("Unsupported Paper version"),
            ProxyReadiness.Ready,
            ProxyReadiness.NotStarted,
            ProxyReadiness.Died,
            ProxyReadiness.TimedOut,
        )

    for (state in all) {
      assertTrue(state.description.isNotBlank(), "$state must describe itself")
      assertTrue(
          state.description.first().isLowerCase(),
          "'${state.description}' continues a headline, so it does not start a new sentence",
      )
    }
  }

  @Test
  fun `the companion's own bootstrap message is carried through to the description`() {
    val failed = ReadinessOutcome.CompanionFailed("Unsupported Paper version (Paper 1.18)")

    assertTrue(failed.description.contains("Unsupported Paper version (Paper 1.18)"))
  }
}
