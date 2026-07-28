package dev.paperplane.cli.server

import com.google.gson.Gson
import dev.paperplane.cli.Versions
import dev.paperplane.cli.testing.LocalHttpServer
import dev.paperplane.cli.testing.readTestResource
import java.net.http.HttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class PaperVersionResolverTest {

  private lateinit var http: LocalHttpServer
  private lateinit var client: HttpClient
  private val gson = Gson()

  @BeforeEach
  fun setUp() {
    http = LocalHttpServer()
    client = HttpClient.newHttpClient()
  }

  @AfterEach
  fun tearDown() {
    http.stop()
  }

  private fun resolver(): PaperVersionResolver = PaperVersionResolver(client, http.baseUrl)

  /** The stable versions [PaperVersionResolver.resolveChoices] offers, newest-first. */
  private fun stableVersions(count: Int): List<String> =
      resolver().resolveChoices(count).filter { it.stable }.map { it.version }

  /**
   * Builds a Fill v3-shaped project response (versions grouped by release line) from a flat list,
   * and marks every one STABLE. Most tests care about selection, not stability, and leaving the
   * channel endpoints unregistered would make every version read as non-stable.
   */
  private fun respondVersions(vararg versions: String) {
    respondVersionList(*versions)
    versions.forEach { respondChannel(it, "STABLE") }
  }

  /** Registers only the project-level version list, leaving channels to the caller. */
  private fun respondVersionList(vararg versions: String) {
    val grouped = versions.groupBy { it.split(".").take(2).joinToString(".") }
    http.serveText("/", gson.toJson(mapOf("versions" to grouped)))
  }

  /**
   * Makes a version's channel endpoint fail outright. Distinct from leaving it unregistered: the
   * `/` context is a prefix match, so an unregistered path answers 200 with the project list, which
   * the resolver reads as "no channel stated" rather than "could not reach Fill".
   */
  private fun failChannel(version: String) {
    http.serveStatus("/versions/$version/builds/latest", 500)
  }

  private fun respondChannel(version: String, channel: String) {
    http.serveText(
        "/versions/$version/builds/latest",
        gson.toJson(mapOf("channel" to channel)),
    )
  }

  private fun respondDetail(version: String, supported: Boolean, minimumJava: Int) {
    http.serveText(
        "/versions/$version",
        gson.toJson(
            mapOf(
                "version" to
                    mapOf(
                        "id" to version,
                        "support" to
                            mapOf("status" to if (supported) "SUPPORTED" else "UNSUPPORTED"),
                        "java" to mapOf("version" to mapOf("minimum" to minimumJava)),
                    )
            )
        ),
    )
  }

  // ── real captured Fill v3 responses (golden) ──────────────────────

  @Test
  fun `resolveLatest parses real Fill v3 project and build-channel responses`() {
    http.serveText("/", readTestResource("/fill/paper-project.json"))
    http.serveText(
        "/versions/26.1.2/builds/latest",
        readTestResource("/fill/paper-26.1.2-builds-latest.json"),
    )
    http.serveText(
        "/versions/26.2/builds/latest",
        readTestResource("/fill/paper-26.2-builds-latest.json"),
    )

    // 26.2 is newer but its real captured build is channel BETA; 26.1.2's is STABLE.
    assertEquals("26.1.2", resolver().resolveLatest())
  }

  @Test
  fun `resolveChoices parses the real per-version detail response`() {
    http.serveText("/", readTestResource("/fill/paper-project.json"))
    http.serveText(
        "/versions/26.1.2/builds/latest",
        readTestResource("/fill/paper-26.1.2-builds-latest.json"),
    )
    http.serveText(
        "/versions/1.21.11/builds/latest",
        readTestResource("/fill/paper-1.21.11-builds-latest.json"),
    )
    http.serveText("/versions/26.1.2", readTestResource("/fill/paper-26.1.2-version.json"))
    http.serveText("/versions/1.21.11", readTestResource("/fill/paper-1.21.11-version.json"))

    val byVersion = resolver().resolveChoices(count = 2).associateBy { it.version }

    // Real captured payloads: 26.1.2 needs Java 25 and is supported; 1.21.11 needs 21 and is EOL.
    assertEquals(25, byVersion.getValue("26.1.2").minimumJava)
    assertTrue(byVersion.getValue("26.1.2").supported)
    assertEquals(21, byVersion.getValue("1.21.11").minimumJava)
    assertFalse(byVersion.getValue("1.21.11").supported)
  }

  // ── channel awareness ─────────────────────────────────────────────

  @Test
  fun `resolveLatest skips a newer beta in favour of an older stable`() {
    // Under the date-based scheme a beta carries no -rc or -pre suffix, so the version string
    // alone cannot rule it out — only the channel can.
    respondVersionList("26.2", "26.1.2")
    respondChannel("26.2", "BETA")
    respondChannel("26.1.2", "STABLE")

    assertEquals("26.1.2", resolver().resolveLatest())
  }

  @Test
  fun `resolveLatest skips an alpha`() {
    respondVersionList("26.1.1", "1.21.11")
    respondChannel("26.1.1", "ALPHA")
    respondChannel("1.21.11", "STABLE")

    assertEquals("1.21.11", resolver().resolveLatest())
  }

  @Test
  fun `resolveLatest falls back to the pin rather than a confirmed pre-release`() {
    // Every channel read fine and none was stable. Handing back 26.2 would be handing back a beta
    // from a method whose entire contract is "never a beta" — and under the date-based scheme the
    // caller cannot tell by looking at the string. A known-stable pin is the honest answer, and it
    // is the same one an unreachable Fill produces, so the promise holds however this fails.
    respondVersionList("26.2", "26.1.2")
    respondChannel("26.2", "BETA")
    respondChannel("26.1.2", "BETA")

    assertEquals(Versions.PAPER_FALLBACK, resolver().resolveLatest())
  }

  @Test
  fun `a channel response without a channel field never counts as stable`() {
    // Deliberately not 1.21.11: that is PAPER_FALLBACK, so it cannot distinguish "walked past the
    // unreadable version and found this one stable" from "gave up and used the pin".
    respondVersionList("26.2", "1.21.10")
    // 26.2's builds/latest is unregistered, so it falls through to the `/` context and answers 200
    // with the project list — a readable response that simply states no channel.
    respondChannel("1.21.10", "STABLE")

    assertEquals("1.21.10", resolver().resolveLatest())
  }

  @Test
  fun `one failing channel endpoint is stepped over, not treated as a pre-release`() {
    respondVersionList("26.2", "26.1.2", "1.21.10")
    failChannel("26.2")
    respondChannel("26.1.2", "STABLE")
    respondChannel("1.21.10", "STABLE")

    val choices = resolver().resolveChoices(2)

    // 26.2 is omitted rather than offered as an unvetted "pre-release" row.
    assertEquals(listOf("26.1.2", "1.21.10"), choices.map { it.version })
    assertTrue(choices.all { it.stable })
  }

  @Test
  fun `an unreachable channel endpoint never yields an unvetted beta as latest`() {
    // Every channel lookup fails, so nothing can be vouched for. Handing back the newest candidate
    // here would scaffold whatever happens to be at the head of the list — 26.2, a BETA — while
    // claiming it is the latest release.
    respondVersionList("26.2", "26.1.2", "1.21.10")
    listOf("26.2", "26.1.2", "1.21.10").forEach { failChannel(it) }

    assertEquals(Versions.PAPER_FALLBACK, resolver().resolveLatest())
  }

  @Test
  fun `a total channel outage does not relabel the catalogue as pre-releases`() {
    val versions = listOf("26.2", "26.1.2", "1.21.10", "1.21.9", "1.21.8")
    respondVersionList(*versions.toTypedArray())
    versions.forEach { failChannel(it) }

    val choices = resolver().resolveChoices(5)

    assertEquals(listOf(Versions.PAPER_FALLBACK), choices.map { it.version })
  }

  @Test
  fun `the walk gives up after consecutive channel failures rather than probing every candidate`() {
    val versions = listOf("26.2", "26.1.2", "1.21.10", "1.21.9", "1.21.8", "1.21.7")
    respondVersionList(*versions.toTypedArray())
    versions.forEach { failChannel(it) }
    val before = http.requestCount

    resolver().resolveLatest()

    // 1 project fetch + at most 3 failed channel lookups; without the cap this walks all six, and
    // against the real Fill each one costs the full request timeout.
    assertTrue(
        http.requestCount - before <= 4,
        "a down Fill must not cost one timeout per candidate (was ${http.requestCount - before})",
    )
  }

  @Test
  fun `an unrecognized channel name never counts as stable`() {
    respondVersionList("26.2", "1.21.11")
    respondChannel("26.2", "EXPERIMENTAL")
    respondChannel("1.21.11", "STABLE")

    assertEquals("1.21.11", resolver().resolveLatest())
  }

  @Test
  fun `channel matching is case-insensitive`() {
    respondVersionList("26.1.2")
    respondChannel("26.1.2", "stable")

    assertEquals("26.1.2", resolver().resolveLatest())
  }

  // ── resolveLatest ─────────────────────────────────────────────────

  @Test
  fun `resolveLatest returns latest version within supported range`() {
    respondVersions(
        "1.18",
        "1.18.2",
        "1.19",
        "1.19.4",
        "1.20",
        "1.20.6",
        "1.21",
        "1.21.4",
        "1.21.10",
    )

    assertEquals("1.21.10", resolver().resolveLatest())
  }

  @Test
  fun `resolveLatest normalizes descending API ordering`() {
    // Fill v3 lists newest-first within each group; the resolver must still order them itself.
    respondVersions("1.21.10", "1.21.4", "1.21", "1.20.6", "1.20")

    assertEquals("1.21.10", resolver().resolveLatest())
  }

  @Test
  fun `resolveLatest sees date-scheme versions as newer than the legacy line`() {
    respondVersions("1.21.11", "26.1.2")

    assertEquals("26.1.2", resolver().resolveLatest())
  }

  @Test
  fun `resolveLatest filters out versions below the support floor`() {
    respondVersions("1.16.5", "1.17.1", "1.18", "1.21.4")

    assertEquals("1.21.4", resolver().resolveLatest())
  }

  @Test
  fun `resolveLatest returns fallback when everything is below the floor`() {
    respondVersions("1.16.5", "1.17.1")

    assertEquals(Versions.PAPER_FALLBACK, resolver().resolveLatest())
  }

  @Test
  fun `resolveLatest returns fallback on non-200 response`() {
    http.serveStatus("/", 500)

    assertEquals(Versions.PAPER_FALLBACK, resolver().resolveLatest())
  }

  @Test
  fun `resolveLatest returns fallback on connection failure`() {
    http.stop()

    assertEquals(Versions.PAPER_FALLBACK, resolver().resolveLatest())
  }

  @Test
  fun `resolveLatest returns fallback on malformed JSON`() {
    http.serveText("/", "not json")

    assertEquals(Versions.PAPER_FALLBACK, resolver().resolveLatest())
  }

  @Test
  fun `resolveLatest filters out suffixed pre-release versions`() {
    respondVersions("1.21.4", "1.21.10", "1.21.11-pre1", "1.21.11-rc1")

    assertEquals("1.21.10", resolver().resolveLatest())
  }

  @Test
  fun `resolveLatest filters out the date-scheme rc suffix form`() {
    // The suffix spelling changed too: 26.2-rc-2, not 1.21.11-rc2.
    respondVersions("26.1.2", "26.2-rc-2")

    assertEquals("26.1.2", resolver().resolveLatest())
  }

  // ── resolveRecent ─────────────────────────────────────────────────

  @Test
  fun `resolveRecent returns last N supported versions`() {
    respondVersions(
        "1.18",
        "1.18.2",
        "1.19",
        "1.19.4",
        "1.20",
        "1.20.6",
        "1.21",
        "1.21.4",
        "1.21.10",
    )

    assertEquals(listOf("1.21.10", "1.21.4", "1.21"), stableVersions(3))
  }

  @Test
  fun `resolveChoices respects count parameter`() {
    respondVersions(
        "1.18",
        "1.18.2",
        "1.19",
        "1.19.4",
        "1.20",
        "1.20.6",
        "1.21",
        "1.21.4",
        "1.21.10",
    )

    assertEquals(listOf("1.21.10", "1.21.4"), stableVersions(2))
  }

  @Test
  fun `resolveChoices filters out versions below the floor`() {
    respondVersions("1.17.1", "1.18", "1.21.4")

    assertEquals(listOf("1.21.4", "1.18"), stableVersions(3))
  }

  @Test
  fun `resolveChoices marks non-stable versions as pre-releases`() {
    respondVersionList("26.2", "26.1.2", "1.21.11")
    respondChannel("26.2", "BETA")
    respondChannel("26.1.2", "STABLE")
    respondChannel("1.21.11", "STABLE")

    assertEquals(listOf("26.1.2", "1.21.11"), stableVersions(3))
  }

  @Test
  fun `resolveChoices returns fallback when nothing is above the floor`() {
    respondVersions("1.16.5", "1.17.1")

    assertEquals(listOf(Versions.PAPER_FALLBACK), stableVersions(3))
  }

  @Test
  fun `resolveChoices returns fallback on connection failure`() {
    http.stop()

    assertEquals(listOf(Versions.PAPER_FALLBACK), stableVersions(3))
  }

  @Test
  fun `resolveChoices returns fallback on non-200 response`() {
    http.serveStatus("/", 500)

    assertEquals(listOf(Versions.PAPER_FALLBACK), stableVersions(3))
  }

  @Test
  fun `resolveChoices returns all when fewer than count`() {
    respondVersions("1.21.4", "1.21.10")

    assertEquals(listOf("1.21.10", "1.21.4"), stableVersions(5))
  }

  // ── resolveChoices ────────────────────────────────────────────────

  @Test
  fun `resolveChoices returns candidates newest-first including pre-releases`() {
    respondVersionList("26.2", "26.1.2", "1.21.11")
    respondChannel("26.2", "BETA")
    respondChannel("26.1.2", "STABLE")
    respondChannel("1.21.11", "STABLE")

    val choices = resolver().resolveChoices(3)

    assertEquals(listOf("26.2", "26.1.2", "1.21.11"), choices.map { it.version })
    assertFalse(choices[0].stable, "26.2 is BETA and must be marked non-stable")
    assertTrue(choices[1].stable)
  }

  @Test
  fun `pre-releases do not crowd stable versions out of the picker`() {
    // The failure this guards: taking the newest N and *then* checking stability means a run of
    // betas at the head of the list leaves the picker with no stable entry at all, and the default
    // selection lands on a pre-release — precisely what the channel check exists to prevent.
    respondVersionList("26.5", "26.4", "26.3", "26.2", "26.1.2", "1.21.11", "1.21.10")
    listOf("26.5", "26.4", "26.3", "26.2").forEach { respondChannel(it, "BETA") }
    listOf("26.1.2", "1.21.11", "1.21.10").forEach { respondChannel(it, "STABLE") }

    val choices = resolver().resolveChoices(3)

    assertEquals(
        listOf("26.5", "26.4", "26.3", "26.2", "26.1.2", "1.21.11", "1.21.10"),
        choices.map { it.version },
        "all four betas are newer than every stable version, and the three stable versions asked " +
            "for must still be present",
    )
    assertEquals(3, choices.count { it.stable })
  }

  @Test
  fun `resolveChoices omits pre-releases stranded behind a newer stable`() {
    // Paper's real 26.1.1 sits behind 26.1.2 exactly like this: an abandoned alpha, not a preview
    // of what is coming.
    respondVersionList("26.1.2", "26.1.1", "1.21.11")
    respondChannel("26.1.2", "STABLE")
    respondChannel("26.1.1", "ALPHA")
    respondChannel("1.21.11", "STABLE")

    val choices = resolver().resolveChoices(2)

    assertEquals(listOf("26.1.2", "1.21.11"), choices.map { it.version })
  }

  @Test
  fun `resolveChoices still returns count stable versions behind a wall of betas`() {
    respondVersionList("26.5", "26.4", "26.3", "1.21.11", "1.21.10", "1.21.9")
    listOf("26.5", "26.4", "26.3").forEach { respondChannel(it, "BETA") }
    listOf("1.21.11", "1.21.10", "1.21.9").forEach { respondChannel(it, "STABLE") }

    assertEquals(listOf("1.21.11", "1.21.10", "1.21.9"), stableVersions(3))
  }

  @Test
  fun `resolveChoices respects count`() {
    respondVersions("26.2", "26.1.2", "1.21.11", "1.21.10")

    assertEquals(2, resolver().resolveChoices(2).size)
  }

  @Test
  fun `resolveChoices offers the pinned fallback on connection failure`() {
    http.stop()

    // Never empty: the wizard must stay usable offline, and making every caller hand-build that
    // entry is how the two copies of the fallback's defaults drifted apart.
    val choices = resolver().resolveChoices()

    assertEquals(listOf(Versions.PAPER_FALLBACK), choices.map { it.version })
    assertTrue(choices.single().stable)
    assertTrue(choices.single().supported)
    assertEquals(Versions.minimumJava(Versions.PAPER_FALLBACK), choices.single().minimumJava)
  }

  @Test
  fun `resolveChoices falls back to the scheme's java floor when detail is absent`() {
    respondVersions("26.1.2", "1.21.11")

    val byVersion = resolver().resolveChoices().associateBy { it.version }

    assertEquals(25, byVersion.getValue("26.1.2").minimumJava)
    assertEquals(21, byVersion.getValue("1.21.11").minimumJava)
  }

  @Test
  fun `resolveChoices treats absent support metadata as supported`() {
    // Refusing to offer a version because Fill omitted a field is worse than offering a stale one.
    respondVersions("1.21.11")

    assertTrue(resolver().resolveChoices().single().supported)
  }

  @Test
  fun `resolveChoices reports support status from detail`() {
    respondVersions("26.1.2", "1.21.11")
    respondDetail("26.1.2", supported = true, minimumJava = 25)
    respondDetail("1.21.11", supported = false, minimumJava = 21)

    val byVersion = resolver().resolveChoices().associateBy { it.version }

    assertTrue(byVersion.getValue("26.1.2").supported)
    assertFalse(byVersion.getValue("1.21.11").supported)
  }

  // ── minimumJava ───────────────────────────────────────────────────

  @Test
  fun `minimumJava reads the live value when available`() {
    respondDetail("26.1.2", supported = true, minimumJava = 25)

    assertEquals(25, resolver().minimumJava("26.1.2"))
  }

  @Test
  fun `minimumJava falls back to the scheme floor when unreachable`() {
    http.stop()

    assertEquals(25, resolver().minimumJava("26.1.2"))
    assertEquals(21, resolver().minimumJava("1.21.11"))
  }

  // ── request cost ──────────────────────────────────────────────────

  @Test
  fun `resolveLatest issues no request for versions past the first stable one`() {
    // Guards against the obvious implementation: eagerly describing every candidate turns a plain
    // `ppl create` into a couple of dozen HTTP round-trips, nearly all of them for versions no
    // caller will ever look at.
    respondVersionList("26.2", "26.1.2", "1.21.11", "1.21.10", "1.21.9")
    respondChannel("26.2", "BETA")
    respondChannel("26.1.2", "STABLE")
    // 1.21.x channel endpoints are deliberately unregistered: reaching them would 404, and the
    // walk must have stopped at 26.1.2 before ever asking.
    val resolver = resolver()

    assertEquals("26.1.2", resolver.resolveLatest())
    // One project-list fetch plus one channel fetch each for 26.2 and 26.1.2.
    assertEquals(3, http.requestCount)
  }

  @Test
  fun `an unreadable version list is asked for once, not once per question`() {
    // The project endpoint answers 500, so the list is unreadable but the request is still
    // counted. The failure used not to be memoized, and two paths ask twice — resolveChoices walks
    // and then probes reachability, and validatePaperVersion calls knows() then suggestions().
    // Behind a black-holed route each repeat is a full connect timeout under the spinner, which is
    // the exact case the 5s timeout was added for.
    http.serveStatus("/", 500)
    val resolver = resolver()
    val before = http.requestCount

    resolver.resolveChoices(5)
    resolver.knows("1.21.11")
    resolver.suggestions(3)

    assertEquals(
        1,
        http.requestCount - before,
        "the project list must be fetched once for the resolver's lifetime, hit or miss",
    )
  }

  @Test
  fun `a failed channel lookup is not re-asked either`() {
    respondVersionList("26.2", "26.1.2")
    failChannel("26.2")
    respondChannel("26.1.2", "STABLE")
    val resolver = resolver()

    resolver.resolveChoices(2)
    val afterFirst = http.requestCount
    resolver.resolveChoices(2)

    assertEquals(
        afterFirst,
        http.requestCount,
        "a second pass must reuse every answer, the unreachable channel included",
    )
  }

  @Test
  fun `metadata is fetched once per version across calls`() {
    respondVersions("26.1.2", "1.21.11")
    respondDetail("26.1.2", supported = true, minimumJava = 25)
    respondDetail("1.21.11", supported = false, minimumJava = 21)
    val resolver = resolver()

    resolver.resolveChoices(2)
    val afterFirst = http.requestCount
    resolver.resolveChoices(2)

    assertEquals(afterFirst, http.requestCount, "second call must be served entirely from cache")
  }

  // ── caching ───────────────────────────────────────────────────────

  @Test
  fun `repeating a resolved query is served from cache`() {
    respondVersions("1.21.4", "1.21.10")
    val resolver = resolver()
    assertEquals("1.21.10", resolver.resolveLatest())

    // Killing the server proves the repeat never went back to the network.
    http.stop()

    assertEquals("1.21.10", resolver.resolveLatest())
  }

  @Test
  fun `a wider query walks further than an earlier narrow one`() {
    // Memoization is per version, not "one call warms the whole list": resolveLatest stops at the
    // first stable version, so a later resolveChoices(2) legitimately has to look one deeper. That
    // laziness is the point — it keeps a plain `ppl create` down to a couple of round-trips.
    respondVersions("1.21.4", "1.21.10")
    val resolver = resolver()
    assertEquals("1.21.10", resolver.resolveLatest())
    val afterLatest = http.requestCount

    assertEquals(
        listOf("1.21.10", "1.21.4"),
        resolver.resolveChoices(2).filter { it.stable }.map { it.version },
    )

    assertTrue(
        http.requestCount > afterLatest,
        "the wider query must fetch 1.21.4's channel, which resolveLatest never needed",
    )
  }

  @Test
  fun `failure is not cached`() {
    val resolver = resolver()
    http.serveStatus("/", 500)
    assertEquals(Versions.PAPER_FALLBACK, resolver.resolveLatest())

    // A transient blip must not stick the instance in fallback mode for its whole life. The 500
    // handler is already bound at "/", so recover on a fresh server the resolver has not seen.
    http.stop()
    http = LocalHttpServer()
    val recovered = PaperVersionResolver(client, http.baseUrl)
    respondVersions("1.21.10")

    assertEquals("1.21.10", recovered.resolveLatest())
  }

  // ── PaperVersionChoice.label ──────────────────────────────────────

  @Test
  fun `label marks the latest stable plainly`() {
    val choice = PaperVersionChoice("26.1.2", stable = true, supported = true, minimumJava = 25)

    assertEquals("26.1.2 (latest)", choice.label(isLatest = true))
    assertEquals("26.1.2", choice.label(isLatest = false))
  }

  @Test
  fun `label flags pre-release and end-of-life versions`() {
    val beta = PaperVersionChoice("26.2", stable = false, supported = true, minimumJava = 25)
    val eol = PaperVersionChoice("1.21.11", stable = true, supported = false, minimumJava = 21)

    assertEquals("26.2 (pre-release)", beta.label(isLatest = false))
    assertEquals("1.21.11 (end of life)", eol.label(isLatest = false))
  }

  @Test
  fun `label combines every note it carries`() {
    // Production-reachable: when no candidate is stable the picker defaults to index 0, so the
    // highlighted entry really is labelled "latest" and "pre-release" at once.
    val beta = PaperVersionChoice("26.2", stable = false, supported = true, minimumJava = 25)
    assertEquals("26.2 (latest, pre-release)", beta.label(isLatest = true))

    val worst = PaperVersionChoice("26.3", stable = false, supported = false, minimumJava = 25)
    assertEquals("26.3 (latest, pre-release, end of life)", worst.label(isLatest = true))
  }

  @Test
  fun `the walk stops at the candidate cap rather than probing the whole catalogue`() {
    // Only bites when Paper publishes a long run of pre-release-only versions — the one case no
    // other test constructs, and the one where an uncapped walk would probe every version listed.
    val betas = (1..30).map { "26.$it" }
    respondVersionList(*betas.toTypedArray())
    betas.forEach { respondChannel(it, "BETA") }
    val before = http.requestCount

    // Terminates, and does not walk all 30.
    resolver().resolveLatest()

    assertTrue(
        http.requestCount - before <= 21,
        "expected at most 1 project fetch + 20 candidates (was ${http.requestCount - before})",
    )
  }
}
