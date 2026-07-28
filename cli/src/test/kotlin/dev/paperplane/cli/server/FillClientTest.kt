package dev.paperplane.cli.server

import com.google.gson.JsonSyntaxException
import dev.paperplane.cli.testing.LocalHttpServer
import dev.paperplane.cli.testing.readTestResource
import java.io.File
import java.io.IOException
import java.net.http.HttpClient
import java.security.MessageDigest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FillClientTest {

  private lateinit var http: LocalHttpServer
  private lateinit var client: HttpClient

  @TempDir lateinit var cacheDir: File

  @BeforeEach
  fun setUp() {
    http = LocalHttpServer()
    client = HttpClient.newHttpClient()
  }

  @AfterEach
  fun tearDown() {
    http.stop()
  }

  private fun fill() = FillClient(client, "Paper")

  private fun sha256(bytes: ByteArray): String =
      MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
        "%02x".format(it.toInt() and 0xff)
      }

  // ── golden: real captured Fill v3 responses (source of truth) ──────

  @Test
  fun `parses real Fill v3 paper builds-latest response shape`() {
    val jar = fill().parseLatestServerJar(readTestResource("/fill/paper-1.21.4-builds-latest.json"))

    assertEquals("paper-1.21.4-232.jar", jar.name)
    assertEquals(
        "https://fill-data.papermc.io/v1/objects/" +
            "5ee4f542f628a14c644410b08c94ea42e772ef4d29fe92973636b6813d4eaffc/paper-1.21.4-232.jar",
        jar.url,
    )
    assertEquals("5ee4f542f628a14c644410b08c94ea42e772ef4d29fe92973636b6813d4eaffc", jar.sha256)
    assertEquals(51437498L, jar.size)
  }

  @Test
  fun `parses real Fill v3 velocity builds-latest response shape`() {
    val jar =
        fill().parseLatestServerJar(readTestResource("/fill/velocity-3.4.0-builds-latest.json"))

    assertEquals("velocity-3.4.0-566.jar", jar.name)
    assertEquals(
        "https://fill-data.papermc.io/v1/objects/" +
            "fb599cbda6a6d01decce5e281f71f51cae7cacffcfafca32a09601f407b0583e/velocity-3.4.0-566.jar",
        jar.url,
    )
    assertEquals("fb599cbda6a6d01decce5e281f71f51cae7cacffcfafca32a09601f407b0583e", jar.sha256)
    assertEquals(17816748L, jar.size)
  }

  @Test
  fun `parseVersionsMap flattens the real Fill v3 project response grouped, newest-first`() {
    val versions = fill().parseVersionsMap(readTestResource("/fill/paper-project.json"))

    // Grouped map keyed by line, newest line first; flatten preserves that order.
    assertEquals("26.2", versions.first())
    assertTrue(versions.contains("1.21.11"))
    assertTrue(versions.contains("1.18"))
  }

  // ── fetch ──────────────────────────────────────────────────────────

  @Test
  fun `fetch throws on non-200`() {
    http.serveStatus("/meta", 500)

    assertThrows(IOException::class.java) { fill().fetch("${http.baseUrl}/meta") }
  }

  // ── downloadVerified integrity ─────────────────────────────────────

  @Test
  fun `downloadVerified writes the jar when size and checksum match`() {
    val bytes = "PAPER-JAR-BYTES".toByteArray()
    http.serveBytes("/jar", bytes)
    val jar = ServerJar("paper.jar", "${http.baseUrl}/jar", sha256(bytes), bytes.size.toLong())

    val out = fill().downloadVerified(jar, cacheDir, "paper-1.21.4.jar")

    assertEquals(File(cacheDir, "paper-1.21.4.jar"), out)
    assertEquals("PAPER-JAR-BYTES", out.readText())
    assertFalse(File(cacheDir, ".paper-1.21.4.jar.tmp").exists())
  }

  @Test
  fun `downloadVerified skips verification when the build advertises no size or checksum`() {
    val bytes = "NO-METADATA".toByteArray()
    http.serveBytes("/jar", bytes)
    val jar = ServerJar("paper.jar", "${http.baseUrl}/jar")

    val out = fill().downloadVerified(jar, cacheDir, "paper-1.21.4.jar")

    assertEquals("NO-METADATA", out.readText())
  }

  @Test
  fun `downloadVerified rejects a size mismatch and leaves no jar behind`() {
    val bytes = "TRUNCATED-BY-PROXY".toByteArray()
    http.serveBytes("/jar", bytes)
    // Advertise a larger size than the body actually served — a silent 200 corruption.
    val jar = ServerJar("paper.jar", "${http.baseUrl}/jar", sha256(bytes), bytes.size + 100L)

    assertThrows(IOException::class.java) {
      fill().downloadVerified(jar, cacheDir, "paper-1.21.4.jar")
    }
    assertFalse(File(cacheDir, "paper-1.21.4.jar").exists())
    assertFalse(File(cacheDir, ".paper-1.21.4.jar.tmp").exists())
  }

  @Test
  fun `downloadVerified rejects a checksum mismatch and leaves no jar behind`() {
    val bytes = "CORRUPTED".toByteArray()
    http.serveBytes("/jar", bytes)
    val jar = ServerJar("paper.jar", "${http.baseUrl}/jar", "0".repeat(64), bytes.size.toLong())

    assertThrows(IOException::class.java) {
      fill().downloadVerified(jar, cacheDir, "paper-1.21.4.jar")
    }
    assertFalse(File(cacheDir, "paper-1.21.4.jar").exists())
    assertFalse(File(cacheDir, ".paper-1.21.4.jar.tmp").exists())
  }

  @Test
  fun `downloadVerified leaves no jar behind when the transfer drops mid-stream`() {
    // Declare 4096 bytes but write only 5 before closing → the client read fails mid-body.
    http.serveTruncated("/jar", 4096L, ByteArray(5))
    val jar = ServerJar("paper.jar", "${http.baseUrl}/jar", "abc", 4096L)

    assertThrows(IOException::class.java) {
      fill().downloadVerified(jar, cacheDir, "paper-1.21.4.jar")
    }
    assertFalse(File(cacheDir, "paper-1.21.4.jar").exists())
    assertFalse(File(cacheDir, ".paper-1.21.4.jar.tmp").exists())
  }

  @Test
  fun `downloadVerified throws and leaves no jar behind on a non-200 download`() {
    http.serveStatus("/jar", 404)
    val jar = ServerJar("paper.jar", "${http.baseUrl}/jar")

    assertThrows(IOException::class.java) {
      fill().downloadVerified(jar, cacheDir, "paper-1.21.4.jar")
    }
    assertFalse(File(cacheDir, "paper-1.21.4.jar").exists())
    assertFalse(File(cacheDir, ".paper-1.21.4.jar.tmp").exists())
  }

  @Test
  fun `downloadVerified creates the cache dir when it does not yet exist`() {
    val nested = File(cacheDir, "nested/cache")
    val bytes = "jar".toByteArray()
    http.serveBytes("/jar", bytes)
    val jar = ServerJar("paper.jar", "${http.baseUrl}/jar", sha256(bytes), bytes.size.toLong())

    val out = FillClient(client, "Paper").downloadVerified(jar, nested, "paper-1.21.4.jar")

    assertTrue(out.exists())
  }

  // ── parseBuildChannel ─────────────────────────────────────────────

  @Test
  fun `parseBuildChannel reads the channel from a real builds-latest response`() {
    // Golden: these are the captured payloads the resolver's stability rule depends on. Under the
    // date-based scheme neither version string carries an -rc/-pre suffix, so the channel field is
    // the only thing separating a release from a beta.
    //
    // The channels below are what these payloads said when captured, and that is the point — the
    // fixtures pin the parser, not Paper's current state. 26.2 has since been promoted to STABLE
    // in place, under the same version string, which is exactly why nothing may infer a channel
    // from a version number.
    assertEquals(
        ReleaseChannel.STABLE,
        fill().parseBuildChannel(readTestResource("/fill/paper-26.1.2-builds-latest.json")),
    )
    assertEquals(
        ReleaseChannel.BETA,
        fill().parseBuildChannel(readTestResource("/fill/paper-26.2-builds-latest.json")),
    )
  }

  @Test
  fun `parseBuildChannel degrades to UNKNOWN rather than throwing`() {
    // A 200 that simply omits `channel`, and a channel name this build of PaperPlane predates.
    // Neither should break resolution; both must stay out of "latest stable".
    assertEquals(ReleaseChannel.UNKNOWN, fill().parseBuildChannel("""{"id":1}"""))
    assertEquals(ReleaseChannel.UNKNOWN, fill().parseBuildChannel("""{"channel":"EXPERIMENTAL"}"""))
    assertEquals(ReleaseChannel.UNKNOWN, fill().parseBuildChannel("""{"channel":null}"""))
  }

  // ── parseVersionDetail ────────────────────────────────────────────

  @Test
  fun `parseVersionDetail reads support and java floor from real responses`() {
    val dateScheme = fill().parseVersionDetail(readTestResource("/fill/paper-26.1.2-version.json"))
    assertEquals(25, dateScheme.minimumJava)
    assertEquals(true, dateScheme.supported)

    val legacy = fill().parseVersionDetail(readTestResource("/fill/paper-1.21.11-version.json"))
    assertEquals(21, legacy.minimumJava)
    assertEquals(false, legacy.supported)
  }

  @Test
  fun `parseVersionDetail degrades each field independently`() {
    // An absent `support` block must read as "not stated" (null), never as end-of-life — and it
    // must not take the Java floor down with it.
    val noSupport = fill().parseVersionDetail("""{"version":{"java":{"version":{"minimum":25}}}}""")
    assertNull(noSupport.supported)
    assertEquals(25, noSupport.minimumJava)

    val noJava = fill().parseVersionDetail("""{"version":{"support":{"status":"SUPPORTED"}}}""")
    assertEquals(true, noJava.supported)
    assertNull(noJava.minimumJava)
  }

  @Test
  fun `parseVersionDetail tolerates nulls and a missing id`() {
    // `id` is not read by anything, so requiring it would discard a usable payload; JSON nulls
    // must not be mistaken for objects.
    val detail = fill().parseVersionDetail("""{"version":{"support":null,"java":null}}""")

    assertNull(detail.supported)
    assertNull(detail.minimumJava)
  }

  @Test
  fun `parseVersionDetail survives every field arriving as the wrong kind`() {
    // The guards exist because Gson's getAsJsonObject/asString/asInt throw on the wrong *kind*, not
    // just on absence — and one unexpected field must not discard the whole response. The null
    // cases above only ever exercise absence, so a guard rewritten as a plain cast still passes
    // them.
    val objectAsPrimitive = fill().parseVersionDetail("""{"version":"26.1.2"}""")
    assertNull(objectAsPrimitive.supported)
    assertNull(objectAsPrimitive.minimumJava)

    val objectAsArray = fill().parseVersionDetail("""{"version":{"support":[],"java":[]}}""")
    assertNull(objectAsArray.supported)
    assertNull(objectAsArray.minimumJava)

    val stringAsObject = fill().parseVersionDetail("""{"version":{"support":{"status":{}}}}""")
    assertNull(stringAsObject.supported)

    val intAsText =
        fill().parseVersionDetail("""{"version":{"java":{"version":{"minimum":"twenty"}}}}""")
    assertNull(intAsText.minimumJava)
  }

  @Test
  fun `parseVersionDetail reports a status other than SUPPORTED as unsupported`() {
    val detail = fill().parseVersionDetail("""{"version":{"support":{"status":"DEPRECATED"}}}""")

    assertEquals(false, detail.supported)
  }

  @Test
  fun `parseBuildChannel reads an alpha, and reads channel names case-insensitively`() {
    // Every captured fixture spells the channel in upper case, so the ignoreCase in
    // ReleaseChannel.parse is untested by them — and ALPHA is never produced at all.
    assertEquals(ReleaseChannel.ALPHA, fill().parseBuildChannel("""{"channel":"ALPHA"}"""))
    assertEquals(ReleaseChannel.STABLE, fill().parseBuildChannel("""{"channel":"stable"}"""))
    assertEquals(ReleaseChannel.BETA, fill().parseBuildChannel("""{"channel":"Beta"}"""))
  }

  @Test
  fun `a body that is not JSON at all throws rather than parsing as an empty response`() {
    // What a captive portal or an intercepting proxy actually returns. JsonSyntaxException is not
    // an IOException, so nothing in the resolver's `runCatching { ... }` chain would have caught it
    // had these parsers been written to swallow only IO failures — this pins that they throw, and
    // that the resolver's callers wrap them.
    val html = "<!doctype html><html><body>Sign in to continue</body></html>"

    assertThrows(JsonSyntaxException::class.java) { fill().parseVersionsMap(html) }
    assertThrows(JsonSyntaxException::class.java) { fill().parseBuildChannel(html) }
    assertThrows(JsonSyntaxException::class.java) { fill().parseVersionDetail(html) }
  }

  @Test
  fun `get preserves the status code where fetch would only throw`() {
    // The distinction MockBukkitCatalog is built on: a 404 is an authoritative "no such artifact",
    // a 5xx says nothing at all.
    http.serveStatus("/gone", 404)
    http.serveStatus("/broken", 500)

    assertEquals(404, fill().get("${http.baseUrl}/gone").statusCode())
    assertEquals(500, fill().get("${http.baseUrl}/broken").statusCode())
    assertThrows(IOException::class.java) { fill().fetch("${http.baseUrl}/gone") }
  }
}
