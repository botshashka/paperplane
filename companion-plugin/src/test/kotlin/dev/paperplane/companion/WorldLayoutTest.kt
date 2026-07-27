package dev.paperplane.companion

import java.io.File
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The two on-disk world shapes, built from directory trees that mirror what a real Paper server of
 * each line leaves behind (see the world-refresh E2E, which drives the same code against both).
 * - Paper 1.21.11 server root: `world/{level.dat, uid.dat, region/, data/, session.lock}`
 * - Paper 26.1.2 server root: `world/{level.dat, dimensions/minecraft/overworld/{region/, data/}}`
 */
class WorldLayoutTest {

  @TempDir lateinit var serverRoot: File

  private fun separateRoot(): File = serverRoot.also {
    File(it, "world").mkdirs()
    File(it, "world/level.dat").writeText("level")
  }

  private fun dimensionRoot(): File =
      File(serverRoot, "world/dimensions/minecraft").also {
        File(it, "overworld/region").mkdirs()
        File(serverRoot, "world/level.dat").apply { parentFile.mkdirs() }.writeText("level")
      }

  // ── detection ───────────────────────────────────────────────────────

  @Test
  fun `a world directly inside the world container is the separate layout`() {
    val layout = WorldLayout.of(File(separateRoot(), "world"), serverRoot)

    assertEquals(WorldLayout.Kind.SEPARATE, layout?.kind)
    assertEquals(serverRoot, layout?.worldRoot)
  }

  @Test
  fun `a world nested under the level directory is the dimension layout`() {
    val root = dimensionRoot()

    val layout = WorldLayout.of(File(root, "overworld"), serverRoot)

    assertEquals(WorldLayout.Kind.DIMENSION, layout?.kind)
    assertEquals(root, layout?.worldRoot)
  }

  @Test
  fun `a relatively-specified container still reads as the same directory`() {
    // A real directory, so canonicalisation has something to resolve `..` against on every
    // filesystem rather than only where Java normalises it lexically.
    val indirect = File(serverRoot, "plugins").apply { mkdirs() }.resolve("..")

    val layout = WorldLayout.of(File(separateRoot(), "world"), indirect)

    assertEquals(
        WorldLayout.Kind.SEPARATE,
        layout?.kind,
        "an unnormalised container must not read as a different directory and flip the layout",
    )
  }

  @Test
  fun `a filesystem root as the primary world directory has no world root to report`() {
    val root = generateSequence(serverRoot) { it.parentFile }.last()

    assertNull(WorldLayout.of(root, serverRoot))
  }

  // ── world data presence ─────────────────────────────────────────────

  @Test
  fun `a separate world is present once it has a level dat`() {
    val layout = WorldLayout(WorldLayout.Kind.SEPARATE, serverRoot)
    File(serverRoot, "devworld/region").mkdirs()

    assertFalse(layout.hasWorldData("devworld"), "region alone is not a loadable separate world")

    File(serverRoot, "devworld/level.dat").writeText("level")

    assertTrue(layout.hasWorldData("devworld"))
  }

  @Test
  fun `a separate world with only the level dat backup still counts`() {
    val layout = WorldLayout(WorldLayout.Kind.SEPARATE, serverRoot)
    File(serverRoot, "devworld").mkdirs()
    File(serverRoot, "devworld/level.dat_old").writeText("level")

    assertTrue(layout.hasWorldData("devworld"))
  }

  @Test
  fun `a dimension world is present once it has any of its own content directories`() {
    val root = dimensionRoot()
    val layout = WorldLayout(WorldLayout.Kind.DIMENSION, root)

    assertFalse(layout.hasWorldData("devworld"))

    File(root, "devworld").mkdirs()

    assertFalse(layout.hasWorldData("devworld"), "an empty directory is not a synced world")

    File(root, "devworld/data").mkdirs()

    assertTrue(layout.hasWorldData("devworld"))
  }

  @Test
  fun `a dimension world is not looked for beside the level, where nothing puts it`() {
    val root = dimensionRoot()
    val layout = WorldLayout(WorldLayout.Kind.DIMENSION, root)
    File(serverRoot, "devworld/region").mkdirs() // the pre-26.x location

    assertFalse(
        layout.hasWorldData("devworld"),
        "a stray legacy-shaped directory must not read as a synced dimension",
    )
  }

  // ── identity ────────────────────────────────────────────────────────

  @Test
  fun `the separate layout reads identity from a real uid dat`() {
    val layout = WorldLayout(WorldLayout.Kind.SEPARATE, serverRoot)
    File(serverRoot, "devworld").mkdirs()
    File(serverRoot, "devworld/uid.dat").writeBytes(capturedUidBytes())

    assertEquals("devworld/uid.dat", layout.identityFile("devworld").relativeTo(serverRoot).path())
    assertEquals(CAPTURED_UID, layout.readIdentity("devworld"))
  }

  @Test
  fun `the dimension layout reads identity from a real world metadata file`() {
    val root = dimensionRoot()
    val layout = WorldLayout(WorldLayout.Kind.DIMENSION, root)
    File(root, "devworld/data/paper").mkdirs()
    File(root, "devworld/data/paper/metadata.dat").writeBytes(capturedMetadataBytes())

    assertEquals(
        "devworld/data/paper/metadata.dat",
        layout.identityFile("devworld").relativeTo(root).path(),
    )
    assertEquals(CAPTURED_METADATA_UUID, layout.readIdentity("devworld"))
  }

  @Test
  fun `an absent identity file claims nothing on either layout`() {
    assertNull(WorldLayout(WorldLayout.Kind.SEPARATE, serverRoot).readIdentity("devworld"))
    assertNull(WorldLayout(WorldLayout.Kind.DIMENSION, dimensionRoot()).readIdentity("devworld"))
  }

  @Test
  fun `a truncated uid dat claims nothing rather than throwing`() {
    val layout = WorldLayout(WorldLayout.Kind.SEPARATE, serverRoot)
    File(serverRoot, "devworld").mkdirs()
    File(serverRoot, "devworld/uid.dat").writeBytes(byteArrayOf(1, 2, 3))

    assertNull(layout.readIdentity("devworld"))
  }

  private fun File.path(): String = path.replace(File.separatorChar, '/')

  private fun capturedUidBytes(): ByteArray = resource("/fixtures/paper-1.21.11-world-uid.dat")

  private fun capturedMetadataBytes(): ByteArray =
      resource("/fixtures/paper-26.1.2-world-metadata.dat")

  private fun resource(path: String): ByteArray =
      checkNotNull(javaClass.getResourceAsStream(path)) { "missing fixture $path" }
          .use { it.readBytes() }

  private companion object {
    /** The UUIDs inside the captured fixtures, read out of them with independent tooling. */
    val CAPTURED_UID: UUID = UUID.fromString("4016d10c-f0c7-4713-84ae-bf2d3ead2c33")
    val CAPTURED_METADATA_UUID: UUID = UUID.fromString("8a7f096a-4e55-4f5e-8dd7-97592efbfd8f")
  }
}
