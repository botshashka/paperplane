package dev.paperplane.cli.server

import dev.paperplane.cli.Versions
import java.net.http.HttpClient
import java.time.Duration

/**
 * A Paper version offered to the user, with the metadata needed to choose between candidates:
 * whether it is a release or a pre-release, whether PaperMC still supports it, and what JVM it
 * needs.
 */
data class PaperVersionChoice(
    val version: String,
    val stable: Boolean,
    val supported: Boolean,
    val minimumJava: Int,
) {
  /** Short parenthetical for pickers — "latest", "beta", "end of life". */
  fun label(isLatest: Boolean): String {
    val notes = buildList {
      if (isLatest) add("latest")
      if (!stable) add("pre-release")
      if (!supported) add("end of life")
    }
    return if (notes.isEmpty()) version else "$version (${notes.joinToString(", ")})"
  }
}

class PaperVersionResolver(
    private val client: HttpClient = HttpClient.newHttpClient(),
    private val baseUrl: String = "https://fill.papermc.io/v3/projects/paper",
) {
  companion object {
    private const val TIMEOUT_SECONDS = 5L

    /**
     * How many versions deep to look for release-channel data. Each candidate costs one extra HTTP
     * round-trip, and callers only ever surface a handful, so this bounds the cost of a Paper line
     * that has gone a long way without a stable build.
     */
    private const val MAX_CANDIDATES = 12
  }

  private val fill = FillClient(client, "Paper", Duration.ofSeconds(TIMEOUT_SECONDS))

  @Volatile private var cachedChoices: List<PaperVersionChoice>? = null

  /**
   * The newest *stable* Paper. Never returns a beta or alpha: under the date-based scheme those
   * carry no suffix on the version string, so handing back "the newest version" would silently
   * scaffold a pre-release server.
   */
  fun resolveLatest(): String =
      choices().firstOrNull { it.stable }?.version
          ?: choices().firstOrNull()?.version
          ?: Versions.PAPER_FALLBACK

  /** Returns the last [count] stable Paper versions, latest last. */
  fun resolveRecent(count: Int = 3): List<String> {
    val stable = choices().filter { it.stable }.take(count).map { it.version }
    return if (stable.isEmpty()) listOf(Versions.PAPER_FALLBACK) else stable.reversed()
  }

  /**
   * Candidate versions newest-first, including pre-releases, for an interactive picker. Lets a
   * developer deliberately target a beta to stay ahead of Paper's releases, while [resolveLatest]
   * keeps the non-interactive default on a stable build.
   */
  fun resolveChoices(count: Int = 5): List<PaperVersionChoice> = choices().take(count)

  /**
   * Every version id Fill lists, newest-first, or empty when the API could not be reached.
   *
   * Empty means "could not check", never "nothing exists" — callers must treat it as an abstention
   * so an explicit `--paper` still works offline.
   */
  fun allVersions(): List<String> =
      runCatching { fill.parseVersionsMap(fill.fetch(baseUrl)) }.getOrDefault(emptyList())

  /** The Java release [version] requires, from Fill; falls back to the scheme's known floor. */
  fun minimumJava(version: String): Int =
      runCatching { fill.parseVersionDetail(fill.fetch("$baseUrl/versions/$version")).minimumJava }
          .getOrNull() ?: Versions.minimumJava(version)

  /**
   * Fetches candidates and resolves each one's channel and platform requirements. Successful
   * results are memoized for the lifetime of this resolver instance so a single wizard run can call
   * [resolveLatest], [resolveRecent], and [resolveChoices] without repeating the round-trips.
   * Failures are NOT cached — a transient network blip should not permanently stick the resolver to
   * fallback mode if the instance happens to be reused.
   */
  private fun choices(): List<PaperVersionChoice> {
    cachedChoices?.let {
      return it
    }
    val result =
        try {
          // Fill v3 groups versions in a map keyed by release line, each list ordered newest-first:
          // {"versions":{"26.2":["26.2","26.2-rc-2"],"1.21":["1.21.11",...]}}. Flatten, drop
          // explicitly-suffixed pre-releases and anything below the support floor, then sort
          // descending so the newest candidates are the ones we spend round-trips on.
          fill
              .parseVersionsMap(fill.fetch(baseUrl))
              .filter { !it.contains("-") && Versions.isSupported(it) }
              .sortedWith { a, b -> Versions.compareVersions(b, a) }
              .take(MAX_CANDIDATES)
              .map { describe(it) }
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
          emptyList()
        }
    if (result.isNotEmpty()) cachedChoices = result
    return result
  }

  /**
   * Resolves one candidate's channel and requirements. A version whose metadata cannot be read is
   * reported as non-stable rather than dropped: it stays visible in an interactive picker but can
   * never become the automatic "latest stable" answer.
   */
  private fun describe(version: String): PaperVersionChoice {
    val channel =
        runCatching {
              fill.parseBuildChannel(fill.fetch("$baseUrl/versions/$version/builds/latest"))
            }
            .getOrDefault(ReleaseChannel.UNKNOWN)
    val detail =
        runCatching { fill.parseVersionDetail(fill.fetch("$baseUrl/versions/$version")) }
            .getOrNull()
    return PaperVersionChoice(
        version = version,
        stable = channel == ReleaseChannel.STABLE,
        // Absent metadata reads as "still supported" — refusing to offer a version because Fill
        // omitted a field would be worse than offering one that is quietly past end-of-life.
        supported = detail?.supported ?: true,
        minimumJava = detail?.minimumJava ?: Versions.minimumJava(version),
    )
  }
}
