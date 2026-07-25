package dev.paperplane.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Unit coverage for the `paper-api` coordinate → `api-version` rule. Paper ships two coordinate
 * schemes and they carry the api-version differently, so one regex cannot serve both.
 */
class ApiVersionParsingTest {

  private val plugin = PaperPlanePlugin()

  // ── legacy scheme ─────────────────────────────────────────────────

  @Test
  fun `legacy coordinate yields the minor line`() {
    assertEquals("1.21", plugin.parseApiVersion("1.21.4-R0.1-SNAPSHOT"))
    assertEquals("1.21", plugin.parseApiVersion("1.21.11-R0.1-SNAPSHOT"))
    assertEquals("1.18", plugin.parseApiVersion("1.18.2-R0.1-SNAPSHOT"))
  }

  @Test
  fun `legacy pre-release coordinate still yields the minor line`() {
    assertEquals("1.21", plugin.parseApiVersion("1.21.11-rc3-R0.1-SNAPSHOT"))
  }

  // ── date-based scheme ─────────────────────────────────────────────

  @Test
  fun `date-scheme coordinate yields the full id`() {
    // Paper's own apiVersioning.json reports currentApiVersion "26.1.2" for this build, so taking
    // the first two segments would declare a looser floor than the project targets.
    assertEquals("26.1.2", plugin.parseApiVersion("26.1.2.build.74-stable"))
    assertEquals("26.2", plugin.parseApiVersion("26.2.build.65-beta"))
  }

  @Test
  fun `date-scheme dynamic coordinate yields the full id`() {
    // This is the form ppl create scaffolds, so it is the one that matters most in practice.
    assertEquals("26.1.2", plugin.parseApiVersion("26.1.2.build.+"))
    assertEquals("26.2", plugin.parseApiVersion("26.2.build.+"))
  }

  @Test
  fun `date-scheme alpha build yields the full id`() {
    assertEquals("26.2", plugin.parseApiVersion("26.2.build.41-alpha"))
  }

  // ── degenerate input ──────────────────────────────────────────────

  @Test
  fun `unparseable coordinate yields null`() {
    assertNull(plugin.parseApiVersion("not-a-version"))
    assertNull(plugin.parseApiVersion(""))
  }

  @Test
  fun `a bare version without a coordinate suffix still parses`() {
    assertEquals("1.21", plugin.parseApiVersion("1.21.4"))
  }
}
