package dev.paperplane.companion

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.GZIPOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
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
  fun `steps over one tag of every NBT id rather than tripping over them`() {
    // The padding writes ids 1-12. A wrong payload width on any single one desynchronises the
    // stream and makes a perfectly valid file read as "no identity claimed" — indistinguishable,
    // from the outside, from a world that genuinely claims nothing. This is the test that says
    // which of the twelve the reader actually gets right.
    val uuid = UUID.randomUUID()
    val file = File(dir, "padded.dat")
    file.writeBytes(MetadataNbt.bytes(uuid, padded = true))

    assertEquals(uuid, WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `an unknown tag id reads as no identity`() {
    val file = File(dir, "unknown-tag.dat")
    // The name has to be there too, or the reader hits EOF reading it and this passes without ever
    // reaching the branch under test.
    file.writeBytes(
        MetadataNbt.bytesWithRootField(terminate = true) {
          writeByte(TAG_UNKNOWN)
          writeUTF("odd")
        }
    )

    assertNull(WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `a negative list length reads as no identity`() {
    val file = File(dir, "negative-list.dat")
    file.writeBytes(
        MetadataNbt.bytesWithRootField {
          writeByte(MetadataNbt.TAG_LIST)
          writeUTF("bad")
          writeByte(MetadataNbt.TAG_INT)
          writeInt(-1)
        }
    )

    assertNull(WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `a non-empty list of TAG_End reads as no identity`() {
    // TAG_End has no payload, so a positive length here describes a stream position that cannot
    // exist. Skipping it as zero-width would silently mis-frame everything after it.
    val file = File(dir, "end-list.dat")
    file.writeBytes(
        MetadataNbt.bytesWithRootField {
          writeByte(MetadataNbt.TAG_LIST)
          writeUTF("bad")
          writeByte(MetadataNbt.TAG_END)
          writeInt(3)
        }
    )

    assertNull(WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `an empty list is legal and stepped over`() {
    val uuid = UUID.randomUUID()
    val file = File(dir, "empty-list.dat")
    file.writeBytes(
        MetadataNbt.bytes(uuid) {
          writeByte(MetadataNbt.TAG_LIST)
          writeUTF("empty")
          writeByte(MetadataNbt.TAG_END)
          writeInt(0)
        }
    )

    assertEquals(uuid, WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `a negative array length reads as no identity`() {
    val file = File(dir, "negative-array.dat")
    file.writeBytes(
        MetadataNbt.bytesWithRootField {
          writeByte(MetadataNbt.TAG_BYTE_ARRAY)
          writeUTF("bad")
          writeInt(-1)
        }
    )

    assertNull(WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `an array that runs past the end of the file reads as no identity`() {
    val file = File(dir, "overlong-array.dat")
    file.writeBytes(
        MetadataNbt.bytesWithRootField {
          writeByte(MetadataNbt.TAG_BYTE_ARRAY)
          writeUTF("bad")
          writeInt(Int.MAX_VALUE / 2)
        }
    )

    assertNull(WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `a uuid int array of the wrong length reads as no identity`() {
    // Reading four ints out of a three-int array would produce a UUID half-built from whatever
    // tag follows it — a plausible-looking identity with no basis in the file.
    val file = File(dir, "short-uuid.dat")
    file.writeBytes(MetadataNbt.bytesWithUuidInts(3))

    assertNull(WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `a data field of the wrong type is not entered as the compound`() {
    val file = File(dir, "data-string.dat")
    file.writeBytes(
        MetadataNbt.bytesWithRootField(terminate = true) {
          writeByte(MetadataNbt.TAG_STRING)
          writeUTF("data")
          writeUTF("not a compound")
        }
    )

    assertNull(WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `a uuid field of the wrong type is not read as the identity`() {
    val file = File(dir, "uuid-longs.dat")
    file.writeBytes(MetadataNbt.bytesWithUuidAsLongArray())

    assertNull(WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `nesting past the depth bound reads as no identity rather than overflowing the stack`() {
    // The depth guard is the only thing between a corrupt file and a StackOverflowError, which is
    // an Error and so is NOT caught by readUuid's `catch (_: IOException)` — it would take the
    // whole companion down with it.
    val file = File(dir, "deep.dat")
    file.writeBytes(MetadataNbt.deeplyNested(depth = 200))

    assertNull(WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `an empty file reads as no identity`() {
    val file = File(dir, "empty.dat").apply { writeBytes(ByteArray(0)) }

    assertNull(WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `a one-byte file reads as no identity`() {
    // Shorter than the gzip magic, so the sniff's short read is the branch under test.
    val file = File(dir, "one-byte.dat").apply { writeBytes(byteArrayOf(0x0a)) }

    assertNull(WorldMetadataNbt.readUuid(file))
  }

  @Test
  fun `a gzip header with no body reads as no identity and releases the file`() {
    // A metadata.dat caught mid-save. GZIPInputStream's constructor reads the header and throws,
    // which happens *before* the caller's `use` can take ownership — so an unguarded open would
    // strand the handle until GC. On Windows a live handle is exactly what makes WorldRefresher's
    // identity-file delete fail, which is the silent-aliasing path this reader exists to prevent.
    val file = File(dir, "truncated-gzip.dat")
    file.writeBytes(byteArrayOf(0x1f, 0x8b.toByte(), 0x08))

    assertNull(WorldMetadataNbt.readUuid(file))
    assertTrue(file.delete(), "the file must not still be held open")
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

    fun bytes(
        uuid: UUID,
        compressed: Boolean = true,
        padded: Boolean = false,
        extra: (DataOutputStream.() -> Unit)? = null,
    ): ByteArray =
        encode(compressed) { out ->
          out.startCompound("")
          out.writeIntTag("DataVersion", DATA_VERSION)
          if (padded) out.writePadding()
          extra?.let { out.it() }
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

    /**
     * A root compound holding one malformed or misdeclared entry, written by [field], ahead of
     * where `data` would be. The reader has to step over it to make progress, so whatever [field]
     * writes is what decides the outcome.
     *
     * [terminate] closes the root compound afterwards, for fields that are well-formed NBT and
     * merely the wrong *type* — a malformed one aborts the walk before the terminator matters.
     */
    fun bytesWithRootField(terminate: Boolean = false, field: DataOutputStream.() -> Unit) =
        encode(compressed = true) { out ->
          out.startCompound("")
          out.field()
          if (terminate) out.writeByte(TAG_END)
        }

    /** `data.uuid` as an int array of [count] ints rather than the four a UUID needs. */
    fun bytesWithUuidInts(count: Int): ByteArray =
        encode(compressed = true) { out ->
          out.startCompound("")
          out.startCompound("data")
          out.writeByte(TAG_INT_ARRAY)
          out.writeUTF("uuid")
          out.writeInt(count)
          repeat(count) { out.writeInt(it) }
          out.writeByte(TAG_END)
          out.writeByte(TAG_END)
        }

    /** `data.uuid` present under the right name but stored as a long array. */
    fun bytesWithUuidAsLongArray(): ByteArray =
        encode(compressed = true) { out ->
          out.startCompound("")
          out.startCompound("data")
          out.writeByte(TAG_LONG_ARRAY)
          out.writeUTF("uuid")
          out.writeInt(2)
          out.writeLong(1L)
          out.writeLong(2L)
          out.writeByte(TAG_END)
          out.writeByte(TAG_END)
        }

    /** [depth] compounds inside one another, as a field the reader must skip past. */
    fun deeplyNested(depth: Int): ByteArray =
        encode(compressed = true) { out ->
          out.startCompound("")
          repeat(depth) { out.startCompound("deep") }
          repeat(depth + 1) { out.writeByte(TAG_END) }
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

    /**
     * One tag of every id 1-12, so the reader's skip table is exercised end to end.
     *
     * Every entry here is a payload width the reader has to know: get one wrong and the stream
     * desynchronises, `data.uuid` is never found, and the file reads as claiming no identity.
     */
    private fun DataOutputStream.writePadding() {
      writeByte(TAG_BYTE)
      writeUTF("b")
      writeByte(1)
      writeByte(TAG_SHORT)
      writeUTF("s")
      writeShort(2)
      writeByte(TAG_INT)
      writeUTF("i")
      writeInt(3)
      writeByte(TAG_LONG)
      writeUTF("l")
      writeLong(4L)
      writeByte(TAG_FLOAT)
      writeUTF("f")
      writeFloat(5f)
      writeByte(TAG_DOUBLE)
      writeUTF("d")
      writeDouble(6.0)
      writeByte(TAG_BYTE_ARRAY)
      writeUTF("bytes")
      writeInt(3)
      write(byteArrayOf(1, 2, 3))
      writeByte(TAG_STRING)
      writeUTF("note")
      writeUTF("skip me")
      writeByte(TAG_LIST)
      writeUTF("list")
      writeByte(TAG_COMPOUND)
      writeInt(1)
      writeByte(TAG_END) // the one (empty) compound in the list
      writeByte(TAG_COMPOUND)
      writeUTF("nested")
      writeByte(TAG_END)
      writeByte(TAG_INT_ARRAY)
      writeUTF("ints")
      writeInt(2)
      writeInt(7)
      writeInt(8)
      writeByte(TAG_LONG_ARRAY)
      writeUTF("longs")
      writeInt(2)
      writeLong(9L)
      writeLong(10L)
    }

    private const val DATA_VERSION = 4790
    const val TAG_END = 0
    const val TAG_BYTE = 1
    const val TAG_SHORT = 2
    const val TAG_INT = 3
    const val TAG_LONG = 4
    const val TAG_FLOAT = 5
    const val TAG_DOUBLE = 6
    const val TAG_BYTE_ARRAY = 7
    const val TAG_STRING = 8
    const val TAG_LIST = 9
    const val TAG_COMPOUND = 10
    const val TAG_INT_ARRAY = 11
    const val TAG_LONG_ARRAY = 12
  }

  /** One past the highest id the reader knows. */
  private val TAG_UNKNOWN = MetadataNbt.TAG_LONG_ARRAY + 1
}
