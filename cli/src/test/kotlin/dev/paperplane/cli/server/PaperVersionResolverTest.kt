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
    http.serveText("/versions/26.1.2", readTestResource("/fill/paper-26.1.2-version.json"))
    http.serveText("/versions/1.21.11", readTestResource("/fill/paper-1.21.11-version.json"))

    val byVersion = resolver().resolveChoices(count = 12).associateBy { it.version }

    // Real captured payloads: 26.1.2 needs Java 25 and is supported; 1.21.11 needs 21 and is EOL.
    assertEquals(25, byVersion.getValue("26.1.2").minimumJava)
    assertTrue(byVersion.getValue("26.1.2").supported)
    assertEquals(21, byVersion.getValue("1.21.11").minimumJava)
    assertFalse(byVersion.getValue("1.21.11").supported)
  }

  // ── channel awareness ─────────────────────────────────────────────

  @Test
  fun `resolveLatest skips a newer beta in favour of an older stable`() {
    // The regression that made this necessary: under the date-based scheme a beta carries no -rc
    // or -pre suffix, so the version string alone cannot rule it out.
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
  fun `resolveLatest falls back to the newest candidate when no channel is stable`() {
    // Better to offer something than to pretend Paper does not exist; the version is still real.
    respondVersionList("26.2", "26.1.2")
    respondChannel("26.2", "BETA")
    respondChannel("26.1.2", "BETA")

    assertEquals("26.2", resolver().resolveLatest())
  }

  @Test
  fun `an unreadable channel never counts as stable`() {
    respondVersionList("26.2", "1.21.11")
    // 26.2's channel endpoint is absent entirely.
    respondChannel("1.21.11", "STABLE")

    assertEquals("1.21.11", resolver().resolveLatest())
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

    assertEquals(listOf("1.21", "1.21.4", "1.21.10"), resolver().resolveRecent(3))
  }

  @Test
  fun `resolveRecent respects count parameter`() {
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

    assertEquals(listOf("1.21.4", "1.21.10"), resolver().resolveRecent(2))
  }

  @Test
  fun `resolveRecent filters out versions below the floor`() {
    respondVersions("1.17.1", "1.18", "1.21.4")

    assertEquals(listOf("1.18", "1.21.4"), resolver().resolveRecent(3))
  }

  @Test
  fun `resolveRecent omits non-stable versions`() {
    respondVersionList("26.2", "26.1.2", "1.21.11")
    respondChannel("26.2", "BETA")
    respondChannel("26.1.2", "STABLE")
    respondChannel("1.21.11", "STABLE")

    assertEquals(listOf("1.21.11", "26.1.2"), resolver().resolveRecent(3))
  }

  @Test
  fun `resolveRecent returns fallback list when nothing is above the floor`() {
    respondVersions("1.16.5", "1.17.1")

    assertEquals(listOf(Versions.PAPER_FALLBACK), resolver().resolveRecent())
  }

  @Test
  fun `resolveRecent returns fallback list on connection failure`() {
    http.stop()

    assertEquals(listOf(Versions.PAPER_FALLBACK), resolver().resolveRecent())
  }

  @Test
  fun `resolveRecent returns fallback list on non-200 response`() {
    http.serveStatus("/", 500)

    assertEquals(listOf(Versions.PAPER_FALLBACK), resolver().resolveRecent())
  }

  @Test
  fun `resolveRecent returns all when fewer than count`() {
    respondVersions("1.21.4", "1.21.10")

    assertEquals(listOf("1.21.4", "1.21.10"), resolver().resolveRecent(5))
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
  fun `resolveChoices respects count`() {
    respondVersions("26.2", "26.1.2", "1.21.11", "1.21.10")

    assertEquals(2, resolver().resolveChoices(2).size)
  }

  @Test
  fun `resolveChoices returns empty on connection failure`() {
    http.stop()

    assertTrue(resolver().resolveChoices().isEmpty())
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

  // ── caching ───────────────────────────────────────────────────────

  @Test
  fun `successful resolution is memoized across calls`() {
    respondVersions("1.21.4", "1.21.10")
    val resolver = resolver()
    assertEquals("1.21.10", resolver.resolveLatest())

    // Serving different data now proves the second call never went back to the network.
    http.stop()

    assertEquals("1.21.10", resolver.resolveLatest())
    assertEquals(listOf("1.21.4", "1.21.10"), resolver.resolveRecent(2))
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
}
