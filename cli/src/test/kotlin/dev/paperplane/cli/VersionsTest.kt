package dev.paperplane.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VersionsTest {

  // ── scheme detection ──────────────────────────────────────────────

  @Test
  fun `isDateScheme is false for the legacy 1x line`() {
    assertFalse(Versions.isDateScheme("1.21.11"))
    assertFalse(Versions.isDateScheme("1.18"))
  }

  @Test
  fun `isDateScheme is true for Paper's date-based versions`() {
    assertTrue(Versions.isDateScheme("26.1.2"))
    assertTrue(Versions.isDateScheme("26.2"))
  }

  @Test
  fun `isDateScheme holds for a future year without needing an update`() {
    assertTrue(Versions.isDateScheme("27.0"))
    assertTrue(Versions.isDateScheme("30.4.1"))
  }

  @Test
  fun `isDateScheme treats an unparseable version as legacy`() {
    // Degrading to the legacy rule keeps a garbage version on the conservative path (Java 21,
    // -R0.1-SNAPSHOT) rather than inventing a date-scheme coordinate for it.
    assertFalse(Versions.isDateScheme("garbage"))
    assertFalse(Versions.isDateScheme(""))
  }

  // ── apiVersion ────────────────────────────────────────────────────

  @Test
  fun `apiVersion extracts major minor from three-part legacy version`() {
    assertEquals("1.21", Versions.apiVersion("1.21.10"))
  }

  @Test
  fun `apiVersion returns two-part legacy version unchanged`() {
    assertEquals("1.18", Versions.apiVersion("1.18"))
  }

  @Test
  fun `apiVersion handles four-part legacy version`() {
    assertEquals("1.21", Versions.apiVersion("1.21.10.1"))
  }

  @Test
  fun `apiVersion returns the full id for date-scheme versions`() {
    // Verified against the shipped paper-api apiVersioning.json:
    // 26.1.2 -> currentApiVersion "26.1.2", 26.2 -> "26.2".
    assertEquals("26.1.2", Versions.apiVersion("26.1.2"))
    assertEquals("26.2", Versions.apiVersion("26.2"))
  }

  // ── mockbukkit ────────────────────────────────────────────────────

  @Test
  fun `mockbukkitArtifact derives artifact name from legacy version`() {
    assertEquals("mockbukkit-v1.21", Versions.mockbukkitArtifact("1.21.10"))
  }

  @Test
  fun `mockbukkitArtifact works with two-part legacy version`() {
    assertEquals("mockbukkit-v1.20", Versions.mockbukkitArtifact("1.20"))
  }

  @Test
  fun `mockbukkitArtifact uses the full id for date-scheme versions`() {
    // The published artifact on Maven Central is mockbukkit-v26.1.2, not mockbukkit-v26.1.
    assertEquals("mockbukkit-v26.1.2", Versions.mockbukkitArtifact("26.1.2"))
  }

  @Test
  fun `offline pins differ per artifact because the artifacts do not overlap`() {
    // mockbukkit-v1.21 stops at 4.110.0; mockbukkit-v26.1.2 starts at 4.111.1. A shared pin cannot
    // resolve for both, so this asymmetry is load-bearing rather than incidental.
    assertEquals("4.108.0", Versions.mockbukkitOfflinePin("1.21.11"))
    assertEquals("4.114.0", Versions.mockbukkitOfflinePin("26.1.2"))
  }

  @Test
  fun `an artifact we have never confirmed has no offline pin`() {
    // MockBukkit has published only mockbukkit-v1.21 and mockbukkit-v26.1.2. Everything else — a
    // Paper newer than MockBukkit's schedule, or an old 1.x line it never covered — must resolve to
    // null so an offline scaffold omits the dependency instead of guessing a coordinate that 404s.
    assertNull(Versions.mockbukkitOfflinePin("26.2"))
    assertNull(Versions.mockbukkitOfflinePin("1.20.6"))
    assertNull(Versions.mockbukkitOfflinePin("1.18.2"))
  }

  @Test
  fun `every offline pin is keyed by the artifact it belongs to`() {
    // Guards the map against an entry keyed by a Paper version or a scheme name, which would make
    // the lookup silently miss and quietly downgrade every offline scaffold.
    Versions.MOCKBUKKIT_OFFLINE_PINS.keys.forEach {
      assertTrue(it.startsWith("mockbukkit-v"), "not an artifact id: $it")
    }
  }

  // ── paper-api coordinates ─────────────────────────────────────────

  @Test
  fun `paperApiCoordinate uses the R01 SNAPSHOT form for legacy versions`() {
    assertEquals("1.21.11-R0.1-SNAPSHOT", Versions.paperApiCoordinate("1.21.11"))
  }

  @Test
  fun `paperApiCoordinate uses a dynamic build version for date-scheme versions`() {
    // There is no -R0.1-SNAPSHOT and no floating alias for 26.x; every published coordinate is
    // build-pinned, so Paper documents the Gradle dynamic form. Verified to resolve against the
    // live repo: 26.1.2.build.+ -> 26.1.2.build.74-stable.
    assertEquals("26.1.2.build.+", Versions.paperApiCoordinate("26.1.2"))
    assertEquals("26.2.build.+", Versions.paperApiCoordinate("26.2"))
  }

  // ── java floor ────────────────────────────────────────────────────

  @Test
  fun `minimumJava tracks the scheme's floor`() {
    // Both verified against Fill's java.version.minimum.
    assertEquals(21, Versions.minimumJava("1.21.11"))
    assertEquals(25, Versions.minimumJava("26.1.2"))
  }

  // ── support floor ─────────────────────────────────────────────────

  @Test
  fun `isSupported accepts the floor and everything above it`() {
    assertTrue(Versions.isSupported(Versions.MIN_SUPPORTED_PAPER))
    assertTrue(Versions.isSupported("1.21.11"))
    assertTrue(Versions.isSupported("26.1.2"))
  }

  @Test
  fun `isSupported rejects versions below the floor`() {
    assertFalse(Versions.isSupported("1.17.1"))
    assertFalse(Versions.isSupported("1.8"))
  }

  @Test
  fun `PAPER_FALLBACK is itself supported`() {
    assertTrue(
        Versions.isSupported(Versions.PAPER_FALLBACK),
        "PAPER_FALLBACK ${Versions.PAPER_FALLBACK} is below MIN_SUPPORTED_PAPER",
    )
  }

  @Test
  fun `PAPER_FALLBACK runs on the JVM the build targets`() {
    // The offline fallback is reached precisely when we cannot ask Fill what Java a version needs,
    // so it has to be one that runs on the JDK PaperPlane itself is built for.
    assertEquals(
        Versions.JAVA_LEGACY,
        Versions.minimumJava(Versions.PAPER_FALLBACK),
        "PAPER_FALLBACK must not require a newer JVM than the legacy floor",
    )
  }

  // ── compareVersions ───────────────────────────────────────────────

  @Test
  fun `compareVersions orders within a line`() {
    assertTrue(Versions.compareVersions("1.21.10", "1.21.4") > 0)
    assertTrue(Versions.compareVersions("1.21", "1.21.1") < 0)
    assertEquals(0, Versions.compareVersions("1.21.4", "1.21.4"))
  }

  @Test
  fun `compareVersions orders date-scheme above legacy`() {
    // A mixed list has to sort sensibly without special-casing, or "newest Paper" picks a 1.x.
    assertTrue(Versions.compareVersions("26.1.2", "1.21.11") > 0)
    assertTrue(Versions.compareVersions("26.2", "26.1.2") > 0)
  }

  @Test
  fun `paperplaneVersion returns non-empty string`() {
    // In test context there's no JAR manifest, so this should return the fallback
    assertTrue(Versions.paperplaneVersion().isNotEmpty())
  }
}
