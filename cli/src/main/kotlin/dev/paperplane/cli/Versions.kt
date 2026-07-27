package dev.paperplane.cli

object Versions {
  /**
   * The oldest Paper this CLI supports. Everything at or above this floor is allowed through; the
   * companion's [dev.paperplane.companion.host.ReflectionProbe] is the real compatibility gate and
   * fails with a precise "Unsupported Paper version" at load time if Paper's internals moved.
   *
   * Deliberately an open floor rather than a list of known versions: an enumeration would filter
   * out every Paper released after this build, so a new release line would silently resolve as
   * absent. A floor plus a runtime probe cannot rot that way.
   */
  const val MIN_SUPPORTED_PAPER = "1.18"

  /**
   * Offline fallback — used only when the PaperMC API is unreachable. Kept on the 1.21 line
   * deliberately: it must run on Java 21, since a machine that cannot reach Fill also cannot be
   * told that 26.x needs Java 25.
   */
  const val PAPER_FALLBACK = "1.21.11"

  // Velocity major series pin — 4.x is published and the blue-green proxy assumes the 3.x API.
  const val VELOCITY_SERIES = "3"

  // Defaults for ppl create scaffolding only (new projects can change these immediately)
  const val GRADLE_WRAPPER = "9.4.1"
  const val KOTLIN = "2.3.20"
  const val SHADOW = "9.4.1"
  /**
   * One version for both `junit-jupiter` and `junit-platform-launcher`, which is only true from
   * JUnit 6 on: the 5.x line versioned the platform separately (jupiter 5.11.4 shipped alongside
   * platform 1.11.4), so the previous `5.11.4` platform pin never existed on Maven Central. It went
   * unnoticed because MockBukkit requires JUnit 6 and quietly conflict-resolved the launcher up to
   * a real version — a scaffold without MockBukkit had no such cover and failed to resolve.
   *
   * Matches the version this repo tests itself with (`gradle/libs.versions.toml`).
   */
  const val JUNIT = "6.0.3"
  const val SPOTLESS = "7.0.2"

  /** Gradle's toolchain download resolver — lets a scaffold fetch the JDK its Paper needs. */
  const val FOOJAY_RESOLVER = "1.0.0"

  /**
   * MockBukkit releases verified to exist, used **only** when Maven Central is unreachable —
   * [dev.paperplane.cli.commands.MockBukkitCatalog] asks the repository itself on the normal path.
   *
   * Keyed by artifact rather than by Paper's version scheme because the pin belongs to the
   * artifact, not to the scheme: `mockbukkit-v1.21` stops at 4.110.0 and `mockbukkit-v26.1.2`
   * *starts* at 4.111.1, so a release that resolves for one resolves for neither of the others. A
   * map makes that structural instead of a comment someone can miss.
   *
   * Only artifacts confirmed published belong here. Adding a plausible-looking guess would
   * reintroduce the exact failure this map exists to prevent: an offline scaffold whose first build
   * cannot resolve. MockBukkit has published only these two artifacts to date.
   */
  val MOCKBUKKIT_OFFLINE_PINS =
      mapOf(
          "mockbukkit-v1.21" to "4.108.0",
          "mockbukkit-v26.1.2" to "4.114.0",
      )

  /** The Java release Paper's date-scheme versions require. Verified via Fill's `java.minimum`. */
  const val JAVA_DATE_SCHEME = 25

  /** The Java release the 1.x line requires. */
  const val JAVA_LEGACY = 21

  /** PaperPlane's own version, read from JAR manifest at runtime. */
  fun paperplaneVersion(): String = Versions::class.java.`package`?.implementationVersion ?: "dev"

  /**
   * User-Agent for PaperMC Fill API requests. Fill rejects generic agents (curl/wget/etc.) and
   * requires a contact URL, so identify ourselves explicitly.
   */
  fun userAgent(): String =
      "paperplane/${paperplaneVersion()} (+https://github.com/botshashka/paperplane)"

  /**
   * True for Paper's date-based versions (26.1.2, 26.2, …), false for the legacy 1.x line.
   *
   * Mojang's old scheme was always `1.<minor>[.<patch>]`; the new one is
   * `<year>.<release>[.<patch>]` starting at 26. So "is the major segment 1?" cleanly separates
   * them and needs no update when 27.x ships.
   */
  fun isDateScheme(mcVersion: String): Boolean =
      (mcVersion.substringBefore('.').toIntOrNull() ?: 1) > 1

  /**
   * The `api-version` a plugin targeting [mcVersion] should declare.
   *
   * The two schemes genuinely differ, verified against the shipped `apiVersioning.json`:
   * - 1.x — the api-version is the minor line: `1.21.10` → `1.21`.
   * - 26.x — the api-version is the full id: `26.1.2` → `26.1.2`, `26.2` → `26.2`.
   *
   * Paper treats api-version as a *floor* and still accepts older values (a plugin declaring `1.18`
   * loads fine on 26.1.2 — verified on a real server), but declaring the version actually targeted
   * is what keeps MockBukkit's artifact name and the generated plugin.yml in step.
   */
  fun apiVersion(mcVersion: String): String =
      if (isDateScheme(mcVersion)) mcVersion else mcVersion.split(".").take(2).joinToString(".")

  /**
   * Derives the MockBukkit artifact name. `1.21.10` → `mockbukkit-v1.21`, `26.1.2` →
   * `mockbukkit-v26.1.2`. MockBukkit names the artifact after the api-version, so this rides
   * [apiVersion] rather than duplicating the split.
   */
  fun mockbukkitArtifact(mcVersion: String): String = "mockbukkit-v${apiVersion(mcVersion)}"

  /**
   * The verified offline pin for [mcVersion]'s MockBukkit artifact, or null when we have never
   * confirmed one — see [MOCKBUKKIT_OFFLINE_PINS] for why "null" is the right answer rather than a
   * best guess.
   */
  fun mockbukkitOfflinePin(mcVersion: String): String? =
      MOCKBUKKIT_OFFLINE_PINS[mockbukkitArtifact(mcVersion)]

  /**
   * The `io.papermc.paper:paper-api` version string for [mcVersion].
   *
   * The coordinate scheme changed with the date-based versions. There is no `-R0.1-SNAPSHOT` and no
   * floating alias for 26.x — every published coordinate is build-pinned (`26.1.2.build.74-stable`)
   * — so Paper documents a Gradle dynamic version instead. Verified to resolve: `26.1.2.build.+` →
   * `26.1.2.build.74-stable`.
   */
  fun paperApiCoordinate(mcVersion: String): String =
      if (isDateScheme(mcVersion)) "$mcVersion.build.+" else "$mcVersion-R0.1-SNAPSHOT"

  /** The minimum Java release [mcVersion] runs on. Paper's 26.x line moved the floor to 25. */
  fun minimumJava(mcVersion: String): Int =
      if (isDateScheme(mcVersion)) JAVA_DATE_SCHEME else JAVA_LEGACY

  /** True when [mcVersion] is at or above [MIN_SUPPORTED_PAPER]. */
  fun isSupported(mcVersion: String): Boolean = compareVersions(mcVersion, MIN_SUPPORTED_PAPER) >= 0

  /**
   * Compares dotted numeric versions ("1.21.10" > "1.21.4" > "1.21"). Non-numeric or missing
   * segments sort as 0, so "1.21" < "1.21.1". Used to normalize Fill's grouped, newest-first
   * version lists into a plain ascending order.
   *
   * Segment-wise numeric comparison also orders the two schemes correctly against each other
   * (26.x > 1.x), so a mixed list sorts sensibly without special-casing.
   */
  fun compareVersions(a: String, b: String): Int {
    val pa = a.split(".")
    val pb = b.split(".")
    for (i in 0 until maxOf(pa.size, pb.size)) {
      val x = pa.getOrNull(i)?.toIntOrNull() ?: 0
      val y = pb.getOrNull(i)?.toIntOrNull() ?: 0
      if (x != y) return x - y
    }
    return 0
  }
}
