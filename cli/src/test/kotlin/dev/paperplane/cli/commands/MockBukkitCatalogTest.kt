package dev.paperplane.cli.commands

import dev.paperplane.cli.Versions
import dev.paperplane.cli.testing.LocalHttpServer
import dev.paperplane.cli.testing.readTestResource
import java.net.http.HttpClient
import java.time.Duration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * The fixtures under `src/test/resources/maven/` are real `curl` captures of
 * `repo1.maven.org/maven2/org/mockbukkit/mockbukkit/<artifact>/maven-metadata.xml`, pasted
 * verbatim. They are the source of truth for this parser: a hand-rolled "looks about right"
 * `<metadata>` would have neatly sorted versions and would never have caught the `v`-prefixed
 * strays that make reading `<release>` mandatory.
 */
class MockBukkitCatalogTest {

  private lateinit var server: LocalHttpServer

  @BeforeEach
  fun setUp() {
    server = LocalHttpServer()
  }

  @AfterEach
  fun tearDown() {
    server.stop()
  }

  private fun catalog() = MockBukkitCatalog(HttpClient.newHttpClient(), server.baseUrl)

  private fun servePath(artifact: String, body: String) =
      server.serveText("/org/mockbukkit/mockbukkit/$artifact/maven-metadata.xml", body)

  // ── golden: real Maven Central payloads ───────────────────────────

  @Test
  fun `parses real Maven Central response shape for the date-scheme artifact`() {
    servePath(
        "mockbukkit-v26.1.2",
        readTestResource("/maven/mockbukkit-v26.1.2-maven-metadata.xml"),
    )

    val resolved = catalog().resolve("26.1.2")

    assertEquals(MockBukkitDependency("mockbukkit-v26.1.2", "4.114.0"), resolved)
    assertEquals("org.mockbukkit.mockbukkit:mockbukkit-v26.1.2:4.114.0", resolved?.coordinate)
  }

  @Test
  fun `parses real Maven Central response shape for the legacy artifact`() {
    servePath("mockbukkit-v1.21", readTestResource("/maven/mockbukkit-v1.21-maven-metadata.xml"))

    val resolved = catalog().resolve("1.21.11")

    // The real document opens with `v4.52.1` / `v4.52.0` — `v`-prefixed strays left over from an
    // older tagging convention — and its <versions> list is not sorted. Anything that picked the
    // first or last entry would emit a coordinate that 404s; <release> is the only correct field.
    assertEquals(MockBukkitDependency("mockbukkit-v1.21", "4.110.0"), resolved)
  }

  @Test
  fun `derives the queried artifact from the Paper version scheme`() {
    servePath("mockbukkit-v1.21", readTestResource("/maven/mockbukkit-v1.21-maven-metadata.xml"))

    catalog().resolve("1.21.11")

    // 1.x asks for the two-part api-version; 26.x would ask for the full id.
    assertEquals(
        "/org/mockbukkit/mockbukkit/mockbukkit-v1.21/maven-metadata.xml",
        server.lastRequestUri,
    )
  }

  // ── absence is authoritative ──────────────────────────────────────

  @Test
  fun `a 404 means there is no MockBukkit for this Paper`() {
    // The live failure this class was written for: Paper promoted 26.2 to STABLE while
    // mockbukkit-v26.2 still 404s, so `ppl create` scaffolded an unresolvable coordinate.
    server.serveStatus("/org/mockbukkit/mockbukkit/mockbukkit-v26.2/maven-metadata.xml", 404)

    assertNull(catalog().resolve("26.2"))
  }

  @Test
  fun `a 404 wins over an offline pin for a different artifact`() {
    // 26.2 must not inherit mockbukkit-v26.1.2's pin just because both are date-scheme versions.
    server.serveStatus("/org/mockbukkit/mockbukkit/mockbukkit-v26.2/maven-metadata.xml", 404)

    assertNull(catalog().resolve("26.2"))
  }

  // ── unreachable degrades to verified pins only ────────────────────

  @Test
  fun `an unreachable repository falls back to a verified pin`() {
    // Nothing is registered at this path, and the default handler 404s — so use a port with no
    // listener at all to model "offline" rather than "absent".
    val offline = MockBukkitCatalog(HttpClient.newHttpClient(), "http://localhost:1/maven2")

    val resolved = offline.resolve("1.21.11")

    assertEquals(MockBukkitDependency("mockbukkit-v1.21", "4.108.0"), resolved)
    assertEquals(Versions.MOCKBUKKIT_OFFLINE_PINS["mockbukkit-v1.21"], resolved?.version)
  }

  @Test
  fun `an unreachable repository never guesses an unverified artifact`() {
    val offline = MockBukkitCatalog(HttpClient.newHttpClient(), "http://localhost:1/maven2")

    // An offline scaffold that emits an unconfirmed coordinate fails on its very first build, which
    // is exactly the failure the network check exists to prevent. Omitting is the safe direction.
    assertNull(offline.resolve("26.2"))
    assertNull(offline.resolve("1.20.6"))
  }

  @Test
  fun `a server error degrades like an outage, not like absence`() {
    // 5xx is not evidence about the artifact, so a verified pin still applies.
    server.serveStatus("/org/mockbukkit/mockbukkit/mockbukkit-v1.21/maven-metadata.xml", 503)

    assertEquals(MockBukkitDependency("mockbukkit-v1.21", "4.108.0"), catalog().resolve("1.21.11"))
  }

  @Test
  fun `a 200 with an unparseable body degrades like an outage`() {
    servePath("mockbukkit-v1.21", "<html><body>proxy interception page</body></html>")

    assertEquals(MockBukkitDependency("mockbukkit-v1.21", "4.108.0"), catalog().resolve("1.21.11"))
  }

  @Test
  fun `a 200 with an unparseable body for an unpinned artifact yields nothing`() {
    servePath("mockbukkit-v26.2", "not xml at all")

    assertNull(catalog().resolve("26.2"))
  }

  // ── parser edge cases ─────────────────────────────────────────────

  @Test
  fun `falls back to latest when release is absent`() {
    val xml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <metadata>
          <groupId>org.mockbukkit.mockbukkit</groupId>
          <artifactId>mockbukkit-v26.2</artifactId>
          <versioning>
            <latest>5.0.0</latest>
            <versions><version>5.0.0</version></versions>
          </versioning>
        </metadata>
        """
            .trimIndent()

    assertEquals("5.0.0", catalog().parseLatestRelease(xml))
  }

  @Test
  fun `metadata with no versioning block yields nothing`() {
    assertNull(catalog().parseLatestRelease("<metadata><artifactId>x</artifactId></metadata>"))
  }

  @Test
  fun `metadata with an empty release yields nothing`() {
    assertNull(
        catalog()
            .parseLatestRelease(
                "<metadata><versioning><release>  </release></versioning></metadata>"
            )
    )
  }

  @Test
  fun `a doctype declaration is refused rather than expanded`() {
    // maven-metadata.xml is fetched over the network and is therefore untrusted input; an external
    // entity must never be able to make the CLI read a local file.
    val xxe =
        """
        <?xml version="1.0"?>
        <!DOCTYPE metadata [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
        <metadata><versioning><release>&xxe;</release></versioning></metadata>
        """
            .trimIndent()

    assertNull(catalog().parseLatestRelease(xxe))
  }

  // ── the newly-published case ──────────────────────────────────────

  @Test
  fun `a newly published artifact is picked up with its own version range`() {
    // When MockBukkit does ship for 26.2 it will start at some release of its own — reusing
    // another artifact's pin would 404 on the version instead of the artifact. Artifact and
    // version are read from the same document precisely so that cannot happen.
    servePath(
        "mockbukkit-v26.2",
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <metadata>
          <groupId>org.mockbukkit.mockbukkit</groupId>
          <artifactId>mockbukkit-v26.2</artifactId>
          <versioning>
            <latest>4.120.0</latest>
            <release>4.120.0</release>
            <versions><version>4.119.0</version><version>4.120.0</version></versions>
          </versioning>
        </metadata>
        """
            .trimIndent(),
    )

    assertEquals(MockBukkitDependency("mockbukkit-v26.2", "4.120.0"), catalog().resolve("26.2"))
  }

  // ── request shape ─────────────────────────────────────────────────

  @Test
  fun `identifies itself, because Maven Central throttles the default Java agent`() {
    servePath("mockbukkit-v1.21", readTestResource("/maven/mockbukkit-v1.21-maven-metadata.xml"))

    catalog().resolve("1.21.11")

    val agent = server.lastRequestHeaders["user-agent"]?.singleOrNull()
    assertEquals(Versions.userAgent(), agent)
  }

  @Test
  fun `the production catalog points at Maven Central and bounds the connect`() {
    // Nothing else constructs the no-arg form, so without this the real base URL and the connect
    // timeout — the thing standing between `ppl create` and a ~75s stall on a black-holed route —
    // are only ever exercised by users.
    val catalog = MockBukkitCatalog()

    val connectTimeout = catalog.httpClient.connectTimeout()
    assertTrue(connectTimeout.isPresent, "a connect timeout must be set, not just a request one")
    assertEquals(Duration.ofSeconds(5), connectTimeout.get())
    assertEquals("https://repo1.maven.org/maven2", catalog.repositoryUrl)
  }

  @Test
  fun `an interrupt restores the flag rather than swallowing it`() {
    // The interrupt branch exists to re-arm the flag it consumed; dropping that line makes a
    // cancelled `ppl create` carry on scaffolding as though nothing happened, and nothing else
    // here would notice.
    server.stop() // so the send blocks long enough to observe the interrupt
    val self = Thread.currentThread()
    val interrupter = Thread { self.interrupt() }

    interrupter.start()
    interrupter.join()
    val resolved = catalog().resolve("26.1.2")

    assertTrue(Thread.interrupted(), "the interrupt flag must be restored for the caller")
    // Unreachable is not evidence about the artifact, so it degrades to the verified pin.
    assertEquals(MockBukkitDependency("mockbukkit-v26.1.2", "4.114.0"), resolved)
  }

  // ── metadata edge cases ───────────────────────────────────────────

  @Test
  fun `a versioning block with neither release nor latest yields nothing`() {
    assertNull(
        catalog()
            .parseLatestRelease(
                """
                <metadata><versioning><versions><version>4.1.0</version></versions></versioning>
                </metadata>
                """
                    .trimIndent()
            )
    )
  }

  @Test
  fun `a padded release value is trimmed`() {
    // Maven writes these with surrounding whitespace often enough that an untrimmed value would
    // reach a Gradle coordinate as `mockbukkit-v1.21:\n  4.108.0\n`.
    assertEquals(
        "4.108.0",
        catalog()
            .parseLatestRelease(
                "<metadata><versioning><release>\n  4.108.0\n  </release>" +
                    "</versioning></metadata>"
            ),
    )
  }
}
