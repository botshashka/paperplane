package dev.paperplane.companion

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.zip.GZIPInputStream

/**
 * Reads the one fact the companion needs out of Paper 26.x's per-world `data/paper/metadata.dat`:
 * the world's UUID. On that line the file is what `uid.dat` used to be — the persisted world
 * identity, and the thing a cloned world directory carries a duplicate of.
 *
 * The file is a small NBT compound written by the server's saved-data storage: `{DataVersion: int,
 * data: {uuid: int[4]}}`, gzip-compressed in practice. The server's own reader sniffs for the
 * compression rather than assuming it, so this one does too.
 *
 * Hand-parsed rather than read through the server's NBT classes: those are NMS, and the companion
 * ships ONE jar across two Paper lines with no compile-time access to either. Everything that is
 * not on the path to `data.uuid` is skipped, so extra fields in a future Paper build cost nothing.
 */
internal object WorldMetadataNbt {

  /** The UUID [file] claims, or null when it is absent, unreadable, or not the shape above. */
  fun readUuid(file: File): UUID? =
      try {
        open(file).use { readRootUuid(it) }
      } catch (_: IOException) {
        null
      }

  /**
   * Opens [file] as an NBT stream, transparently inflating a gzip member. Mirrors the server's own
   * sniff: saved data is written compressed, but the reader accepts either.
   *
   * The wrap is guarded because [GZIPInputStream]'s constructor reads the header and throws on a
   * truncated one — a real outcome for a `metadata.dat` caught mid-save. The caller's `use` only
   * runs once this returns, so an unguarded throw would strand the file handle until GC, and on
   * Windows a live handle makes the identity-file delete in [WorldRefresher] fail.
   */
  private fun open(file: File): DataInputStream {
    val bytes: InputStream = file.inputStream().buffered()
    return try {
      bytes.mark(GZIP_MAGIC.size)
      val header = ByteArray(GZIP_MAGIC.size)
      val read = bytes.read(header)
      bytes.reset()
      val gzipped = read == GZIP_MAGIC.size && header.contentEquals(GZIP_MAGIC)
      DataInputStream(if (gzipped) GZIPInputStream(bytes) else bytes)
    } catch (e: IOException) {
      bytes.close()
      throw e
    }
  }

  /** Walks the root compound down to `data.uuid` and decodes it, or null if that path is absent. */
  private fun readRootUuid(input: DataInputStream): UUID? {
    if (input.readByte().toInt() != TAG_COMPOUND) return null
    input.readUTF() // the root compound's name, conventionally empty
    val positioned =
        input.seek(KEY_DATA, TAG_COMPOUND) &&
            input.seek(KEY_UUID, TAG_INT_ARRAY) &&
            input.readInt() == UUID_INTS
    if (!positioned) return null
    // Mojang's UUID<->int[4] encoding: most-significant half first, each half a pair of ints.
    val mostHigh = input.readInt()
    val mostLow = input.readInt()
    val leastHigh = input.readInt()
    val leastLow = input.readInt()
    return UUID(joinInts(mostHigh, mostLow), joinInts(leastHigh, leastLow))
  }

  private fun joinInts(high: Int, low: Int): Long =
      (high.toLong() shl Int.SIZE_BITS) or (low.toLong() and INT_MASK)

  /**
   * Advances through the compound the stream is positioned inside, skipping entries until the one
   * named [name] with tag id [type] is reached. True when positioned at that entry's payload; false
   * when the compound ended first (the entry is absent).
   */
  private fun DataInputStream.seek(name: String, type: Int): Boolean {
    while (true) {
      val tag = readByte().toInt()
      if (tag == TAG_END) return false
      val entryName = readUTF()
      if (tag == type && entryName == name) return true
      skipPayload(tag, depth = 0)
    }
  }

  /** Skips the payload of a tag of id [tag], whose header has already been consumed. */
  @Suppress("CyclomaticComplexMethod") // one branch per NBT tag id; a table would read worse
  private fun DataInputStream.skipPayload(tag: Int, depth: Int) {
    if (depth > MAX_DEPTH) throw IOException("NBT nested deeper than $MAX_DEPTH")
    when (tag) {
      TAG_BYTE -> skipExactly(Byte.SIZE_BYTES.toLong())
      TAG_SHORT -> skipExactly(Short.SIZE_BYTES.toLong())
      TAG_INT,
      TAG_FLOAT -> skipExactly(Int.SIZE_BYTES.toLong())
      TAG_LONG,
      TAG_DOUBLE -> skipExactly(Long.SIZE_BYTES.toLong())
      TAG_BYTE_ARRAY -> skipArray(Byte.SIZE_BYTES)
      TAG_STRING -> skipExactly(readUnsignedShort().toLong())
      TAG_LIST -> skipList(depth)
      TAG_COMPOUND -> skipCompound(depth)
      TAG_INT_ARRAY -> skipArray(Int.SIZE_BYTES)
      TAG_LONG_ARRAY -> skipArray(Long.SIZE_BYTES)
      else -> throw IOException("unknown NBT tag id $tag")
    }
  }

  private fun DataInputStream.skipList(depth: Int) {
    val elementTag = readByte().toInt()
    val length = readInt()
    if (length < 0) throw IOException("negative NBT list length $length")
    if (elementTag == TAG_END && length > 0) throw IOException("non-empty NBT list of TAG_End")
    repeat(length) { skipPayload(elementTag, depth + 1) }
  }

  private fun DataInputStream.skipCompound(depth: Int) {
    while (true) {
      val tag = readByte().toInt()
      if (tag == TAG_END) return
      readUTF() // entry name
      skipPayload(tag, depth + 1)
    }
  }

  private fun DataInputStream.skipArray(elementBytes: Int) {
    val length = readInt()
    if (length < 0) throw IOException("negative NBT array length $length")
    skipExactly(length.toLong() * elementBytes)
  }

  /** [DataInputStream.skipBytes] is allowed to skip fewer bytes than asked; this one is not. */
  private fun DataInputStream.skipExactly(count: Long) {
    var remaining = count
    while (remaining > 0) {
      val skipped = skip(remaining)
      if (skipped <= 0) throw IOException("NBT stream ended with $remaining bytes left to skip")
      remaining -= skipped
    }
  }

  private val GZIP_MAGIC = byteArrayOf(0x1f, 0x8b.toByte())

  private const val KEY_DATA = "data"
  private const val KEY_UUID = "uuid"

  /** A UUID is stored as four ints, most-significant first. */
  private const val UUID_INTS = 4

  private const val INT_MASK = 0xFFFF_FFFFL

  /** Bounds recursion on a corrupt or hostile file; real metadata nests two deep. */
  private const val MAX_DEPTH = 64

  // NBT tag ids, https://minecraft.wiki/w/NBT_format.
  private const val TAG_END = 0
  private const val TAG_BYTE = 1
  private const val TAG_SHORT = 2
  private const val TAG_INT = 3
  private const val TAG_LONG = 4
  private const val TAG_FLOAT = 5
  private const val TAG_DOUBLE = 6
  private const val TAG_BYTE_ARRAY = 7
  private const val TAG_STRING = 8
  private const val TAG_LIST = 9
  private const val TAG_COMPOUND = 10
  private const val TAG_INT_ARRAY = 11
  private const val TAG_LONG_ARRAY = 12
}
