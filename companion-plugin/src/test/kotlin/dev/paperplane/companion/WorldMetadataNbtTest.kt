package dev.paperplane.companion

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.GZIPOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The 26.x world-identity reader, anchored on a metadata file captured from a real Paper 26.1.2
 * server: `world/dimensions/minecraft/devworld/data/paper/metadata.dat` after the world-refresh
 * E2E, copied in verbatim. A hand-rolled fixture would only prove the parser agrees with this
 * test's idea of the format — the whole point is that Paper's idea is the one that counts.
 *
 * [MetadataNbt] then writes the same shape so the collision scenarios can name their own UUIDs; it
 * is pinned to the parser by a round-trip test, and the parser is pinned to Paper by the golden
 * one, so neither can drift alone.
 */
class WorldMetadataNbtTest {

  @TempDir lateinit var dir: File

  /** The UUID in the captured file, read out of it with an independent NBT dump. */
  private val capturedUuid: UUID = UUID.fromString("8a7f096a-4e55-4f5e-8dd7-97592efbfd8f")

  private fun fixture(): File {
    val bytes =
        checkNotNull(javaClass.getResourceAsStream("/fixtures/paper-26.1.2-world-metadata.dat")) {
              "missing the captured Paper 26.1.2 metadata fixture"
            }
            .use { it.readBytes() }
    return File(dir, "metadata.dat").also { it.writeBytes(bytes) }
  }

  @Test
  fun `parses a real Paper 26 world metadata file`() {
    assertEquals(capturedUuid, WorldMetadataNbt.readUuid(fixture()))
  }

  @Test
  fun `parses the same shape uncompressed — the server's own reader accepts either`() {
    val plain = File(dir, "plain.dat")
    plain.writeBytes(MetadataNbt.bytes(capturedUuid, compressed = false))

    assertEquals(capturedUuid, WorldMetadataNbt.readUuid(plain))
  }

  @Test
  fun `round-trips a written identity, so the collision fixtures below mean what they say`() {
    val uuid = UUID.fromString("11112222-3333-4444-5555-666677778888")
    val file = File(dir, "written.dat")
    file.writeBytes(MetadataNbt.bytes(uuid))

    assertEquals(uuid, WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `skips fields it does not need rather than tripping over them`() {
    val uuid = UUID.randomUUID()
    val file = File(dir, "padded.dat")
    file.writeBytes(MetadataNbt.bytes(uuid, padded = true))

    assertEquals(uuid, WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `a missing file reads as no identity claimed`() {
    assertNull(WorldMetadataNbt.readUuid(File(dir, "absent.dat")))
  }

  @Test
  fun `a truncated file reads as no identity rather than throwing`() {
    val file = File(dir, "truncated.dat")
    val whole = MetadataNbt.bytes(capturedUuid, compressed = false)
    file.writeBytes(whole.copyOf(whole.size / 2))

    assertNull(WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `a file that is not NBT at all reads as no identity`() {
    val file = File(dir, "garbage.dat").apply { writeText("definitely not NBT") }

    assertNull(WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `a compound without the uuid path reads as no identity`() {
    val file = File(dir, "no-uuid.dat")
    file.writeBytes(MetadataNbt.bytesWithoutUuid())

    assertNull(WorldMetadataNbt.readUuid(file))
  }

  /**
   * Writes Paper's `{DataVersion: int, data: {uuid: int[4]}}` saved-data shape. Test-only, and
   * deliberately minimal — the golden test above is what proves the production reader handles the
   * real thing.
   */
  object MetadataNbt {

    fun bytes(uuid: UUID, compressed: Boolean = true, padded: Boolean = false): ByteArray =
        encode(compressed) { out ->
          out.startCompound("")
          out.writeIntTag("DataVersion", DATA_VERSION)
          if (padded) out.writePadding()
          out.startCompound("data")
          if (padded) out.writePadding()
          out.writeUuid("uuid", uuid)
          out.writeByte(TAG_END) // data
          out.writeByte(TAG_END) // root
        }

    fun bytesWithoutUuid(): ByteArray =
        encode(compressed = true) { out ->
          out.startCompound("")
          out.writeIntTag("DataVersion", DATA_VERSION)
          out.startCompound("data")
          out.writeByte(TAG_END)
          out.writeByte(TAG_END)
        }

    private fun encode(compressed: Boolean, body: (DataOutputStream) -> Unit): ByteArray {
      val sink = ByteArrayOutputStream()
      val stream = if (compressed) GZIPOutputStream(sink) else sink
      DataOutputStream(stream).use(body)
      return sink.toByteArray()
    }

    private fun DataOutputStream.startCompound(name: String) {
      writeByte(TAG_COMPOUND)
      writeUTF(name)
    }

    private fun DataOutputStream.writeIntTag(name: String, value: Int) {
      writeByte(TAG_INT)
      writeUTF(name)
      writeInt(value)
    }

    private fun DataOutputStream.writeUuid(name: String, uuid: UUID) {
      writeByte(TAG_INT_ARRAY)
      writeUTF(name)
      writeInt(4)
      writeInt((uuid.mostSignificantBits shr Int.SIZE_BITS).toInt())
      writeInt(uuid.mostSignificantBits.toInt())
      writeInt((uuid.leastSignificantBits shr Int.SIZE_BITS).toInt())
      writeInt(uuid.leastSignificantBits.toInt())
    }

    /** One tag of every kind the reader must be able to step over without understanding it. */
    private fun DataOutputStream.writePadding() {
      writeByte(TAG_STRING)
      writeUTF("note")
      writeUTF("skip me")
      writeByte(TAG_LONG_ARRAY)
      writeUTF("longs")
      writeInt(2)
      writeLong(1L)
      writeLong(2L)
      writeByte(TAG_LIST)
      writeUTF("list")
      writeByte(TAG_COMPOUND)
      writeInt(1)
      writeByte(TAG_END) // the one (empty) compound in the list
      writeByte(TAG_COMPOUND)
      writeUTF("nested")
      writeByte(TAG_END)
    }

    private const val DATA_VERSION = 4790
    private const val TAG_END = 0
    private const val TAG_INT = 3
    private const val TAG_STRING = 8
    private const val TAG_LIST = 9
    private const val TAG_COMPOUND = 10
    private const val TAG_INT_ARRAY = 11
    private const val TAG_LONG_ARRAY = 12
  }
}
