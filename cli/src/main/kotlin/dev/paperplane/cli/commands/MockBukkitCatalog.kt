package dev.paperplane.cli.commands

import dev.paperplane.cli.Versions
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.SAXException

/** A MockBukkit release that is known to exist, ready to be written into a generated build file. */
data class MockBukkitDependency(val artifact: String, val version: String) {
  val coordinate: String
    get() = "org.mockbukkit.mockbukkit:$artifact:$version"
}

/**
 * Answers the one question the scaffold actually needs: **is there a MockBukkit release for this
 * Paper, and which one?**
 *
 * `ppl create` used to infer that from Paper's own release channel — STABLE was taken to mean the
 * artifact exists. That proxy is wrong in both directions and broke on Paper 26.2: Paper promoted
 * it to STABLE while `mockbukkit-v26.2` still 404s, so the happy path scaffolded a build that could
 * not resolve. MockBukkit publishes one artifact per api-version on its own schedule and never
 * backfills, so nothing about Paper's channel predicts it. Only Maven Central knows.
 *
 * The artifact name and its version are read from the *same* metadata document on purpose. They are
 * one fact, not two: `mockbukkit-v1.21` stops at 4.110.0 and `mockbukkit-v26.1.2` *starts* at
 * 4.111.1, so pairing a freshly-discovered artifact with a version pinned for a different one 404s
 * on the version instead of the artifact — the same failure wearing a different hat.
 *
 * [resolve] returns null for "no MockBukkit here", which callers must render as an omitted
 * dependency *and* a test source that does not import it; see [ProjectTemplates].
 */
open class MockBukkitCatalog(
    private val client: HttpClient = defaultClient(),
    private val baseUrl: String = "https://repo1.maven.org/maven2",
) {
  companion object {
    private const val TIMEOUT_SECONDS = 5L

    /**
     * A connect timeout as well as a request timeout — `HttpRequest.timeout` only bounds the
     * exchange once the connection is up, so a black-holed route would otherwise stall `ppl create`
     * on the OS default of ~75s behind a spinner.
     */
    private fun defaultClient(): HttpClient =
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS)).build()
  }

  /**
   * The MockBukkit release to scaffold for [mcVersion], or null when there is none to scaffold.
   *
   * The two failure directions are deliberately not symmetric:
   * - **404 — the artifact does not exist.** Authoritative. Returns null.
   * - **Unreachable (offline, proxy, 5xx).** Not evidence about the artifact, so this falls back to
   *   [Versions.mockbukkitOfflinePin], which only knows artifacts already verified to be published.
   *   An unverified artifact stays null rather than being guessed at.
   *
   * Guessing in the other direction — emitting a coordinate we could not confirm — is what this
   * class exists to stop, and it fails at the user's very first build. Omitting one we could have
   * confirmed only costs them a commented-out line they can uncomment. So an outage degrades to the
   * scaffold that always builds.
   */
  open fun resolve(mcVersion: String): MockBukkitDependency? {
    val artifact = Versions.mockbukkitArtifact(mcVersion)
    return when (val fetched = fetch(artifact)) {
      Fetch.Absent -> null
      Fetch.Unavailable -> offlinePin(artifact)
      // A 200 carrying an unparseable body is Maven Central misbehaving, not proof of absence,
      // so it degrades the same way an outage does.
      is Fetch.Found ->
          parseLatestRelease(fetched.body)?.let { MockBukkitDependency(artifact, it) }
              ?: offlinePin(artifact)
    }
  }

  /**
   * The three outcomes [resolve] must tell apart. Modelled as a type rather than a nullable body
   * because "the repository says there is no such artifact" and "we could not ask" are opposite
   * answers here, and collapsing them would make an outage silently omit a MockBukkit that exists —
   * or worse, make a 404 fall through to a pin and emit a coordinate that cannot resolve.
   */
  private sealed interface Fetch {
    data class Found(val body: String) : Fetch

    /** HTTP 404 — authoritative: MockBukkit has not published this artifact. */
    object Absent : Fetch

    /** Offline, 5xx, interrupted — says nothing about the artifact. */
    object Unavailable : Fetch
  }

  private fun fetch(artifact: String): Fetch {
    val url = "$baseUrl/org/mockbukkit/mockbukkit/$artifact/maven-metadata.xml"
    return try {
      val response =
          client.send(
              HttpRequest.newBuilder()
                  .uri(URI.create(url))
                  .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                  .header("User-Agent", Versions.userAgent())
                  .build(),
              HttpResponse.BodyHandlers.ofString(),
          )
      when (response.statusCode()) {
        HttpURLConnection.HTTP_OK -> Fetch.Found(response.body())
        HttpURLConnection.HTTP_NOT_FOUND -> Fetch.Absent
        else -> Fetch.Unavailable
      }
    } catch (_: IOException) {
      Fetch.Unavailable
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      Fetch.Unavailable
    }
  }

  private fun offlinePin(artifact: String): MockBukkitDependency? =
      Versions.MOCKBUKKIT_OFFLINE_PINS[artifact]?.let { MockBukkitDependency(artifact, it) }

  /**
   * Reads `<versioning><release>` from a `maven-metadata.xml`, falling back to `<latest>`.
   *
   * Deliberately not "the last `<version>` in the list": `mockbukkit-v1.21`'s real metadata opens
   * with `v4.52.1` and `v4.52.0` — `v`-prefixed strays that predate the artifact's current naming —
   * so the list is neither sorted nor uniformly parseable. `<release>` is the field Maven maintains
   * for exactly this question.
   */
  internal fun parseLatestRelease(xml: String): String? {
    val doc =
        try {
          parseSecurely(xml)
        } catch (_: SAXException) {
          return null
        } catch (_: IOException) {
          return null
        }
    val versioning = doc.getElementsByTagName("versioning").item(0) as? Element ?: return null
    return textOf(versioning, "release") ?: textOf(versioning, "latest")
  }

  private fun textOf(parent: Element, tag: String): String? =
      parent.getElementsByTagName(tag).item(0)?.textContent?.trim()?.takeIf { it.isNotEmpty() }

  /**
   * Parses untrusted remote XML with external entities and DOCTYPEs disabled — a document fetched
   * over the network must never be able to make the CLI open a file or a socket.
   */
  private fun parseSecurely(xml: String): Document {
    val factory = DocumentBuilderFactory.newInstance()
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
    factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
    factory.isXIncludeAware = false
    factory.isExpandEntityReferences = false
    return factory.newDocumentBuilder().parse(xml.byteInputStream())
  }
}
