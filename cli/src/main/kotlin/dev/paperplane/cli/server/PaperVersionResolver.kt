package dev.paperplane.cli.server

import dev.paperplane.cli.Versions
import dev.paperplane.cli.util.timeoutHttpClient
import java.net.http.HttpClient
import java.time.Duration
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
    private val client: HttpClient = defaultClient(),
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

    /**
     * How many channel lookups may fail back-to-back before the walk gives up. Distinguishes one
     * flaky endpoint, which is worth stepping over, from Fill being down, where continuing would
     * spend [MAX_CANDIDATES] × [TIMEOUT_SECONDS] behind a spinner to learn nothing.
     */
    private const val MAX_CONSECUTIVE_FAILURES = 3

    /**
     * How many candidates past the ones actually wanted to warm channels for before the walk runs.
     * Covers the pre-releases that sit ahead of the newest stable version: the walk steps over
     * those without counting them, so prefetching exactly as many as are wanted would leave the
     * tail to the sequential path.
     */
    private const val PREFETCH_MARGIN = 3

    /** Concurrency cap for [inParallel]. Bounds the thread pool, unrelated to walk depth. */
    private const val MAX_PARALLEL_REQUESTS = 8

    private fun defaultClient(): HttpClient = timeoutHttpClient(Duration.ofSeconds(TIMEOUT_SECONDS))
  }

  private val fill = FillClient(client, "Paper", Duration.ofSeconds(TIMEOUT_SECONDS))

  @Volatile private var cachedVersions: List<String>? = null
  private val channels = ConcurrentHashMap<String, Optional<ReleaseChannel>>()
  private val details = ConcurrentHashMap<String, Optional<VersionDetail>>()

  /**
   * The newest *stable* Paper, or the pinned fallback when no stable version could be confirmed.
   *
   * Never returns a beta or alpha, whatever went wrong: under the date-based scheme a pre-release
   * carries no suffix on the version string, so "the newest version" is indistinguishable from a
   * release by inspection and handing it back would silently scaffold a pre-release server. A
   * known-stable pin is the honest answer both when Fill was unreachable and when every channel
   * read fine and none of them was stable.
   */
  fun resolveLatest(): String =
      walk(stableWanted = 1).stable.firstOrNull() ?: Versions.PAPER_FALLBACK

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
   *
   * Never returns empty: an unreachable Fill degrades to the pinned fallback so the wizard stays
   * usable offline, rather than making every caller reinvent that entry.
   */
  fun resolveChoices(count: Int = 5): List<PaperVersionChoice> {
    val walked = walk(stableWanted = count)
    // `ahead` is deliberately uncapped: pre-releases are additive to the stable slots, not
    // competing for them. It cannot balloon, because a walk that stops on an unreadable channel
    // never reclassifies the catalogue as one long run of pre-releases.
    val versions = walked.ahead + walked.stable
    if (versions.isEmpty()) {
      // Skip the detail lookup when the version list itself was unreadable: Fill is down, so this
      // would only spend a second timeout behind the spinner to learn nothing. The walk already
      // asked, and `versions()` memoizes the answer either way, so asking again is free.
      val fillReachable = versions().isNotEmpty()
      val detail = if (fillReachable) detail(Versions.PAPER_FALLBACK) else null
      return listOf(describe(Versions.PAPER_FALLBACK, ReleaseChannel.STABLE, detail))
    }
    // Detail lookups are independent of each other and of the walk, so one round-trip generation
    // instead of one per version.
    val resolved = inParallel(versions) { detail(it) }
    return versions.mapIndexed { i, version ->
      describe(version, walked.channels[version] ?: ReleaseChannel.UNKNOWN, resolved[i])
    }
  }

  /**
   * Whether Fill lists [version] at all, or null when the version list could not be fetched.
   *
   * Null means "could not check", never "does not exist" — callers must abstain so an explicit
   * `--paper` still works offline.
   */
  fun knows(version: String): Boolean? = versions().takeIf { it.isNotEmpty() }?.contains(version)

  /** Recent installable versions, newest-first — what to suggest after an unknown `--paper`. */
  fun suggestions(count: Int): List<String> = candidates().take(count)

  /**
   * The Java release Paper itself *states* for [version], or null when Fill could not be read.
   *
   * Reading it live is what keeps the floor from rotting: the day Paper raises it again, this
   * reports the new value without a PaperPlane release. Callers that must not act on a guess —
   * anything that would refuse to launch — need this rather than [minimumJava].
   */
  fun statedMinimumJava(version: String): Int? = detail(version)?.minimumJava

  /** [statedMinimumJava], falling back to the scheme's known floor when Fill cannot be read. */
  fun minimumJava(version: String): Int =
      statedMinimumJava(version) ?: Versions.minimumJava(version)

  /** Newest-first walk results: stable versions, plus pre-releases ahead of all of them. */
  private data class Walk(
      val ahead: List<String>,
      val stable: List<String>,
      val channels: Map<String, ReleaseChannel>,
  )

  /**
   * Walks candidates newest-first, resolving each one's channel, until [stableWanted] stable
   * versions are in hand. Stopping on that condition rather than on a fixed window is what keeps
   * the picker's stable entries intact no matter how many pre-releases sit at the head of the list,
   * and it keeps the common case cheap: [resolveLatest] normally settles after one or two lookups.
   *
   * A channel that cannot be *fetched* is skipped, never counted as non-stable: an outage is not
   * evidence about a version, and treating it as one would relabel the whole catalogue
   * "pre-release". Skipping rather than stopping means one flaky endpoint still lets a readable
   * stable version further down win, while [MAX_CONSECUTIVE_FAILURES] keeps a total outage from
   * spending the full candidate list × the request timeout behind a spinner.
   *
   * The loop stays sequential — its early stop is the whole point — but when several stable
   * versions are wanted, the channels it will ask for are fetched concurrently first, so a picker
   * costs one round-trip generation instead of one per version. [channel] memoizes, so the loop
   * then reads a warm map.
   *
   * Deliberately not done for [stableWanted] == 1: [resolveLatest] normally stops on the first
   * candidate, so prefetching would trade one request for four and make the *common* path more
   * expensive to speed up a rare one.
   */
  private fun walk(stableWanted: Int): Walk {
    val stable = mutableListOf<String>()
    val ahead = mutableListOf<String>()
    val seen = mutableMapOf<String, ReleaseChannel>()
    var consecutiveFailures = 0
    val candidates = candidates()
    if (stableWanted > 1) prefetchChannels(candidates.take(stableWanted + PREFETCH_MARGIN))
    for (version in candidates) {
      val channel = channel(version)
      if (channel == null) {
        if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) break
        continue
      }
      consecutiveFailures = 0
      seen[version] = channel
      if (channel == ReleaseChannel.STABLE) {
        stable += version
        if (stable.size >= stableWanted) break
      } else if (stable.isEmpty()) {
        // Candidates are ordered newest-first, so anything non-stable seen before the first stable
        // version is necessarily newer than all of them — no version comparison needed.
        ahead += version
      }
    }
    return Walk(ahead, stable, seen)
  }

  /**
   * Warms [channels] for the versions the walk is about to ask about, concurrently.
   *
   * Strictly an optimization: every entry it fills is one [channel] would have fetched anyway, and
   * a miss costs nothing because [channel] memoizes those too — the walk's failure cap then bites
   * on the cached answers rather than re-timing-out against a dead endpoint.
   */
  private fun prefetchChannels(versions: List<String>) {
    if (versions.size <= 1) return
    inParallel(versions) { channel(it) }
  }

  /** Supported, non-pre-release-suffixed version ids, newest-first, capped at [MAX_CANDIDATES]. */
  private fun candidates(): List<String> =
      versions()
          .filter { !it.contains("-") && Versions.isSupported(it) }
          .sortedWith { a, b -> Versions.compareVersions(b, a) }
          .take(MAX_CANDIDATES)

  /**
   * The flat version list from Fill's project response, memoized for this resolver's lifetime — an
   * empty result included.
   *
   * Caching the failure matters as much as caching the success. A resolver serves exactly one
   * command invocation (see `CreateCommand.newResolver`, which constructs a fresh one per call
   * precisely so a long-lived CLI object cannot serve a stale list), and several paths ask twice:
   * [resolveChoices] walks and then probes reachability, `validatePaperVersion` calls [knows] and
   * then [suggestions]. Re-asking an endpoint that just timed out only doubles the wait behind the
   * spinner — which is the case the connect timeout exists for.
   */
  private fun versions(): List<String> {
    cachedVersions?.let {
      return it
    }
    // Fill v3 groups versions in a map keyed by release line, each list newest-first:
    // {"versions":{"26.2":["26.2","26.2-rc-2"],"1.21":["1.21.11",...]}}.
    val fetched =
        runCatching { fill.parseVersionsMap(fill.fetch(baseUrl)) }.getOrDefault(emptyList())
    cachedVersions = fetched
    return fetched
  }

  /**
   * A version's release channel, or null when Fill could not be read at all.
   *
   * The two are deliberately distinct: an *unrecognized* channel name degrades to
   * [ReleaseChannel.UNKNOWN] — visible in a picker, never the automatic answer — whereas an
   * unreachable endpoint is not evidence about the version and must not be read as one.
   *
   * Misses are memoized alongside hits, like [detail], so [prefetchChannels] and the walk that
   * follows it never pay for the same dead endpoint twice.
   */
  private fun channel(version: String): ReleaseChannel? =
      channels
          .computeIfAbsent(version) {
            Optional.ofNullable(
                runCatching {
                      fill.parseBuildChannel(fill.fetch("$baseUrl/versions/$version/builds/latest"))
                    }
                    .getOrNull()
            )
          }
          .orElse(null)

  /**
   * A version's support status and Java floor, or null when Fill could not be read.
   *
   * Misses are memoized too. A resolver lives for one command invocation, so re-asking an endpoint
   * that just failed only multiplies the wait behind the spinner.
   */
  private fun detail(version: String): VersionDetail? =
      details
          .computeIfAbsent(version) {
            Optional.ofNullable(
                runCatching { fill.parseVersionDetail(fill.fetch("$baseUrl/versions/$version")) }
                    .getOrNull()
            )
          }
          .orElse(null)

  private fun describe(
      version: String,
      channel: ReleaseChannel,
      detail: VersionDetail?,
  ): PaperVersionChoice =
      PaperVersionChoice(
          version = version,
          stable = channel == ReleaseChannel.STABLE,
          // Absent metadata reads as "still supported" — refusing to offer a version because Fill
          // omitted a field would be worse than offering one that is quietly past end-of-life.
          supported = detail?.supported ?: true,
          minimumJava = detail?.minimumJava ?: Versions.minimumJava(version),
      )

  private fun <T, R> inParallel(items: List<T>, work: (T) -> R): List<R> {
    if (items.size <= 1) return items.map(work)
    val pool = Executors.newFixedThreadPool(minOf(items.size, MAX_PARALLEL_REQUESTS))
    try {
      return items.map { CompletableFuture.supplyAsync({ work(it) }, pool) }.map { it.join() }
    } finally {
      pool.shutdown()
      pool.awaitTermination(TIMEOUT_SECONDS * 2, TimeUnit.SECONDS)
    }
  }
}
