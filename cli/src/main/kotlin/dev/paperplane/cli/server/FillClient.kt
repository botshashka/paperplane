package dev.paperplane.cli.server

import com.google.gson.Gson
import com.google.gson.JsonObject
import dev.paperplane.cli.Versions
import dev.paperplane.cli.plugins.atomicMoveOrFallback
import dev.paperplane.cli.util.fileDigestHex
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Download coordinates for a single Paper/Velocity build's server jar, parsed from a Fill v3 build.
 * [sha256] and [size] are the build's advertised integrity metadata; either may be absent on older
 * or non-standard responses, in which case that check is skipped.
 */
internal data class ServerJar(
    val name: String,
    val url: String,
    val sha256: String? = null,
    val size: Long? = null,
)

/**
 * A Paper release channel, as reported on a build. This is the only trustworthy stability signal
 * under Paper's date-based scheme: a version on any channel is spelled exactly like a release —
 * none carries the `-rc`/`-pre` suffix the 1.x line used — so the version string alone cannot be
 * trusted. Channels also move (a beta is promoted to stable in place, under the same version
 * string), which is why this is read per build rather than pinned anywhere.
 */
internal enum class ReleaseChannel {
  STABLE,
  BETA,
  ALPHA,
  UNKNOWN;

  companion object {
    fun parse(raw: String?): ReleaseChannel =
        entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: UNKNOWN
  }
}

/**
 * A version's platform requirements, from a Fill v3 `versions/{id}` response. [minimumJava] is the
 * JVM release the server refuses to start below — Paper's 26.x line moved it from 21 to 25.
 *
 * Both fields are nullable because Fill states them independently: null means "not stated", which
 * callers must not confuse with "stated as false". Reading an absent `support` block as end-of-life
 * would brand a perfectly current version as dead.
 */
internal data class VersionDetail(
    val supported: Boolean?,
    val minimumJava: Int?,
)

/**
 * Thin client for the PaperMC Fill v3 API, shared by [PaperDownloader], [VelocityDownloader], and
 * [PaperVersionResolver]. Centralizes the required User-Agent header, the response-shape parsing,
 * and — crucially — integrity-checked jar downloads, so the three callers keep only their
 * project-specific selection logic.
 *
 * [projectLabel] ("Paper" / "Velocity") is woven into error messages; [timeout] applies to metadata
 * fetches when set.
 */
internal class FillClient(
    private val client: HttpClient,
    private val projectLabel: String,
    private val timeout: Duration? = null,
) {
  private val gson = Gson()

  /**
   * GETs [url] as text with the required User-Agent (and optional [timeout]), preserving the status
   * code. Use this when the *distinction* between statuses is the answer — a 404 meaning "no such
   * artifact" versus a 5xx meaning "ask again later". [fetch] is the entry point for the common
   * case where any non-200 is simply a failure.
   */
  fun get(url: String): HttpResponse<String> {
    val builder =
        HttpRequest.newBuilder().uri(URI.create(url)).header("User-Agent", Versions.userAgent())
    if (timeout != null) builder.timeout(timeout)
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
  }

  /** GETs [url] as text with the Fill User-Agent (and optional [timeout]); throws on non-200. */
  fun fetch(url: String): String {
    val response = get(url)
    if (response.statusCode() != HttpURLConnection.HTTP_OK) {
      throw IOException("$projectLabel API request failed: HTTP ${response.statusCode()} for $url")
    }
    return response.body()
  }

  /**
   * Parses a Fill v3 `builds/latest` response into the server jar's coordinates + integrity data.
   */
  fun parseLatestServerJar(json: String): ServerJar {
    val build = gson.fromJson(json, JsonObject::class.java)
    val serverDefault = build.getAsJsonObject("downloads").getAsJsonObject("server:default")
    return ServerJar(
        name = serverDefault.get("name").asString,
        url = serverDefault.get("url").asString,
        sha256 = serverDefault.getAsJsonObject("checksums")?.get("sha256")?.asString,
        size = serverDefault.get("size")?.asLong,
    )
  }

  /**
   * Flattens a Fill v3 project response's grouped `versions` map — {"1.21":["1.21.11",...],...} —
   * into a flat list of version strings, preserving the API's grouped, newest-first order.
   */
  fun parseVersionsMap(json: String): List<String> =
      gson.fromJson(json, JsonObject::class.java).getAsJsonObject("versions").entrySet().flatMap {
          (_, list) ->
        list.asJsonArray.map { it.asString }
      }

  /**
   * Reads the release channel from a Fill v3 `builds/latest` response. Absent or unrecognized
   * channels degrade to [ReleaseChannel.UNKNOWN] rather than throwing — an unfamiliar channel name
   * should make a version *ineligible* for "latest stable", not break resolution outright.
   */
  fun parseBuildChannel(json: String): ReleaseChannel =
      ReleaseChannel.parse(
          gson.fromJson(json, JsonObject::class.java)?.optString("channel"),
      )

  /**
   * Parses a Fill v3 `versions/{id}` response into the version's support status and Java floor.
   * Each field degrades to null on its own, so one missing block never discards the other — a
   * response that states `java.version.minimum` but omits `support` still yields the Java floor.
   */
  fun parseVersionDetail(json: String): VersionDetail {
    val version = gson.fromJson(json, JsonObject::class.java)?.optObject("version")
    val status = version?.optObject("support")?.optString("status")
    val minimumJava = version?.optObject("java")?.optObject("version")?.optInt("minimum")
    return VersionDetail(
        supported = status?.equals("SUPPORTED", ignoreCase = true),
        minimumJava = minimumJava,
    )
  }

  // Fill states each field independently, and a JSON `null` is a value, not an absence. Gson's
  // getAsJsonObject/asString/asInt all throw on the wrong kind, which would turn one unexpected
  // field into a discarded response — so every read below treats "missing" and "wrong type" alike.
  private fun JsonObject.optObject(name: String): JsonObject? =
      get(name)?.takeIf { it.isJsonObject }?.asJsonObject

  private fun JsonObject.optString(name: String): String? =
      get(name)?.takeIf { it.isJsonPrimitive }?.asString

  private fun JsonObject.optInt(name: String): Int? =
      get(name)?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()

  /**
   * Downloads [jar] into [cacheDir] as [finalName], verifying advertised size + SHA-256 before
   * publishing. The body streams to a temp file that is atomically moved into place ONLY after
   * verification, and is always deleted on the way out, so an interrupted transfer, a truncated
   * proxy response, or a checksum mismatch can never leave a corrupt jar at the final cache path.
   */
  fun downloadVerified(jar: ServerJar, cacheDir: File, finalName: String): File {
    cacheDir.mkdirs()
    val target = File(cacheDir, finalName)
    val tmp = File(cacheDir, ".$finalName.tmp")
    try {
      val request =
          HttpRequest.newBuilder()
              .uri(URI.create(jar.url))
              .header("User-Agent", Versions.userAgent())
              .build()
      val response = client.send(request, HttpResponse.BodyHandlers.ofFile(tmp.toPath()))
      if (response.statusCode() != HttpURLConnection.HTTP_OK) {
        throw IOException("Failed to download $projectLabel: HTTP ${response.statusCode()}")
      }
      verifyIntegrity(tmp, jar)
      atomicMoveOrFallback(tmp.toPath(), target.toPath())
      return target
    } finally {
      tmp.delete()
    }
  }

  private fun verifyIntegrity(file: File, jar: ServerJar) {
    jar.size?.let { expected ->
      val actual = file.length()
      if (actual != expected) {
        throw IOException(
            "$projectLabel download size mismatch: expected $expected bytes, got $actual"
        )
      }
    }
    jar.sha256?.let { expected ->
      val actual = sha256Of(file)
      if (!actual.equals(expected, ignoreCase = true)) {
        throw IOException(
            "$projectLabel download checksum mismatch: expected $expected, got $actual"
        )
      }
    }
  }

  private fun sha256Of(file: File): String = fileDigestHex(file, "SHA-256")
}
