package dev.paperplane.cli.devserver

import dev.paperplane.cli.server.PaperServerManager.ReadinessOutcome
import dev.paperplane.cli.server.VelocityManager.ProxyReadiness
import dev.paperplane.cli.ui.TerminalUI

/**
 * Indent that lines a cause up under the headline text rather than under the ✗ itself.
 *
 * [TerminalUI.error] puts its message at column 5 (two spaces, the ✗, two more), while
 * [TerminalUI.status] starts at column 2 — so an unindented cause hangs to the LEFT of the line it
 * explains and reads as a separate, unrelated remark. Three spaces closes the gap. Pinned by
 * `RestartModeRenderTest`, which compares the two columns rather than the literal text.
 */
private const val CAUSE_INDENT = "   "

/**
 * How every dev-server mode renders a server or proxy that never came up.
 *
 * The headline is per-call-site ("Server failed to start", "Standby server failed to start"), the
 * cause comes from the outcome, and both are emitted here so the shape can't drift between the four
 * places that report this. The cause is a [TerminalUI.status] — dim, indented under the headline —
 * not a second [TerminalUI.error]: one step failed, and one ✗ is what says so.
 *
 * ```
 *   ✗  Server failed to start 12.4s
 *      the companion failed to enable: Unsupported Paper version (Paper 1.18)
 * ```
 *
 * The managers deliberately render nothing themselves, so a cause reaches the terminal exactly once
 * no matter how many stages it passed through on the way here.
 */
internal fun TerminalUI.readinessFailed(
    headline: String,
    duration: String?,
    cause: ReadinessOutcome,
) = failedWithCause(headline, duration, cause.description)

/** [readinessFailed] for the Velocity proxy. See [ProxyReadiness]. */
internal fun TerminalUI.proxyReadinessFailed(
    headline: String,
    duration: String?,
    cause: ProxyReadiness,
) = failedWithCause(headline, duration, cause.description)

/**
 * The shared body. Split out rather than duplicated because the alignment between the two lines is
 * the whole point — two copies is two places for it to drift apart.
 */
private fun TerminalUI.failedWithCause(headline: String, duration: String?, cause: String) {
  error(headline, duration)
  status(CAUSE_INDENT + cause)
}

/**
 * The same failure phrased for the companion's in-game chat broadcast, where there is no ✗ line
 * above it to give the headline context. Players watching a rebuild get the cause too — for a
 * blue/green swap they are the ones actually blocked by it.
 */
internal fun ReadinessOutcome.asBroadcast(headline: String): String = "$headline: $description"
