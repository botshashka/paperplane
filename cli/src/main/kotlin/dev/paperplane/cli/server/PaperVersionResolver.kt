package dev.paperplane.cli.server

import dev.paperplane.cli.Versions
import java.net.http.HttpClient
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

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
  /** Short parenthetical for pickers — "latest", "pre-release", "end of life". */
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
     * Hard stop on how deep the newest-first walk will go. Only bites when Paper has published an
     * unusually long run of pre-release-only versions; the walk normally stops as soon as it has
     * the stable versions its caller asked for.
     */
    private const val MAX_CANDIDATES = 20
  }

  private val fill = FillClient(client, "Paper", Duration.ofSeconds(TIMEOUT_SECONDS))

  @Volatile private var cachedVersions: List<String>? = null
  private val channels = ConcurrentHashMap<String, ReleaseChannel>()
  private val details = ConcurrentHashMap<String, VersionDetail>()

  /**
   * The newest *stable* Paper. Never returns a beta or alpha: under the date-based scheme those
   * carry no suffix on the version string, so handing back "the newest version" would silently
   * scaffold a pre-release server.
   */
  fun resolveLatest(): String =
      // Falls through to the newest candidate when every one is pre-release or unreadable: naming a
      // real version beats pretending Paper does not exist.
      walk(stableWanted = 1).stable.firstOrNull()
          ?: candidates().firstOrNull()
          ?: Versions.PAPER_FALLBACK

  /** Returns the last [count] stable Paper versions, latest last. */
  fun resolveRecent(count: Int = 3): List<String> {
    val stable = walk(stableWanted = count).stable
    return if (stable.isEmpty()) listOf(Versions.PAPER_FALLBACK) else stable.reversed()
  }

  /**
   * Versions to offer in an interactive picker, newest-first.
   *
   * [count] counts *stable* versions, and pre-releases are additive rather than competing for the
   * same slots — otherwise a run of betas at the head of the list would crowd every stable version
   * out of the picker and leave a pre-release as the only thing to pick.
   *
   * Only pre-releases *newer than every stable version* are included. A developer opting into a
   * beta wants what is coming next; an alpha stranded behind a newer stable release (Paper's 26.1.1
   * sits behind 26.1.2 exactly like this) is just an abandoned build.
   */
  fun resolveChoices(count: Int = 5): List<PaperVersionChoice> {
    val walked = walk(stableWanted = count)
    return (walked.ahead + walked.stable).map { describe(it) }
  }

  /**
   * Every version id Fill lists, or empty when the API could not be reached.
   *
   * Empty means "could not check", never "nothing exists" — callers must treat it as an abstention
   * so an explicit `--paper` still works offline.
   */
  fun allVersions(): List<String> = versions()

  /** The Java release [version] requires, from Fill; falls back to the scheme's known floor. */
  fun minimumJava(version: String): Int =
      detail(version)?.minimumJava ?: Versions.minimumJava(version)

  /** Newest-first walk results: stable versions, plus pre-releases ahead of all of them. */
  private data class Walk(val ahead: List<String>, val stable: List<String>)

  /**
   * Walks candidates newest-first, resolving each one's channel, until [stableWanted] stable
   * versions are in hand. Stopping on that condition rather than on a fixed window is what keeps
   * the picker's stable entries intact no matter how many pre-releases sit at the head of the list,
   * and it keeps the common case cheap: [resolveLatest] normally settles after one or two lookups.
   */
  private fun walk(stableWanted: Int): Walk {
    val stable = mutableListOf<String>()
    val ahead = mutableListOf<String>()
    for (version in candidates()) {
      if (channel(version) == ReleaseChannel.STABLE) {
        stable += version
        if (stable.size >= stableWanted) break
        // Candidates are ordered newest-first, so anything non-stable seen before the first stable
        // version is necessarily newer than all of them — no version comparison needed.
      } else if (stable.isEmpty()) {
        ahead += version
      }
    }
    return Walk(ahead, stable)
  }

  /** Supported, non-pre-release-suffixed version ids, newest-first, capped at [MAX_CANDIDATES]. */
  private fun candidates(): List<String> =
      versions()
          .filter { !it.contains("-") && Versions.isSupported(it) }
          .sortedWith { a, b -> Versions.compareVersions(b, a) }
          .take(MAX_CANDIDATES)

  /**
   * The flat version list from Fill's project response. Memoized for the lifetime of this resolver
   * so a single wizard run does not refetch it. Failures are NOT cached — a transient network blip
   * should not permanently stick the resolver to fallback mode if the instance is reused.
   */
  private fun versions(): List<String> {
    cachedVersions?.let {
      return it
    }
    // Fill v3 groups versions in a map keyed by release line, each list newest-first:
    // {"versions":{"26.2":["26.2","26.2-rc-2"],"1.21":["1.21.11",...]}}.
    val fetched =
        runCatching { fill.parseVersionsMap(fill.fetch(baseUrl)) }.getOrDefault(emptyList())
    if (fetched.isNotEmpty()) cachedVersions = fetched
    return fetched
  }

  /**
   * A version's release channel. Unreadable metadata degrades to [ReleaseChannel.UNKNOWN], which is
   * never treated as stable — so a version we cannot vouch for stays visible in a picker but can
   * never become the automatic answer. Failures are not memoized.
   */
  private fun channel(version: String): ReleaseChannel {
    channels[version]?.let {
      return it
    }
    val resolved =
        runCatching {
              fill.parseBuildChannel(fill.fetch("$baseUrl/versions/$version/builds/latest"))
            }
            .getOrNull() ?: return ReleaseChannel.UNKNOWN
    channels[version] = resolved
    return resolved
  }

  /** A version's support status and Java floor, or null when Fill could not be read. */
  private fun detail(version: String): VersionDetail? {
    details[version]?.let {
      return it
    }
    val resolved =
        runCatching { fill.parseVersionDetail(fill.fetch("$baseUrl/versions/$version")) }
            .getOrNull() ?: return null
    details[version] = resolved
    return resolved
  }

  private fun describe(version: String): PaperVersionChoice {
    val detail = detail(version)
    return PaperVersionChoice(
        version = version,
        stable = channel(version) == ReleaseChannel.STABLE,
        // Absent metadata reads as "still supported" — refusing to offer a version because Fill
        // omitted a field would be worse than offering one that is quietly past end-of-life.
        supported = detail?.supported ?: true,
        minimumJava = detail?.minimumJava ?: Versions.minimumJava(version),
    )
  }
}
