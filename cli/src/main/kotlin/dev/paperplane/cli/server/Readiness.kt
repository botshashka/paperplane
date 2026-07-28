package dev.paperplane.cli.server

/**
 * What a Paper server and a Velocity proxy have in common when they are asked whether they came up:
 * a state that either is ready or explains why it isn't.
 *
 * The two state sets are genuinely different — the proxy has no companion, so readiness is a port
 * poll and there are fewer ways to fail — but everything that *reports* a failure treats them
 * identically. This supertype is what lets that reporting exist once instead of per manager.
 */
interface Readiness {
  /** Written to be read as-is in an error message, with no headline of its own. */
  val description: String

  /**
   * True for the one state that means it came up.
   *
   * Named here rather than left to `=== Ready` at each call site: referential identity silently
   * stops being correct the day a `Ready` gains state and becomes a class rather than an object.
   */
  val isReady: Boolean
}
