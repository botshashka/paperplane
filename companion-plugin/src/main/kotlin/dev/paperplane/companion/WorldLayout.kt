package dev.paperplane.companion

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import org.bukkit.Server

/**
 * Where a running Paper server keeps a Bukkit world's files, and how that world's identity is
 * stored. The two Paper lines answer both questions differently and the companion ships as ONE jar
 * for both, so every on-disk assumption the world primitives make goes through here.
 * - **[Kind.SEPARATE]** (Paper ≤ 1.21.x): each Bukkit world is its own directory directly under the
 *   world container, holding `level.dat`, `region/`, and a `uid.dat` carrying the world UUID.
 * - **[Kind.DIMENSION]** (Paper 26.x): each Bukkit world is a dimension directory inside the ONE
 *   level directory — `<level>/dimensions/<namespace>/<world>` — holding `region/` and `data/`,
 *   with the world UUID in `data/paper/metadata.dat`. There is no per-world `level.dat` and no
 *   `uid.dat`: the level's single `level.dat` lives two levels up and belongs to no one world.
 *
 * [worldRoot] is the directory that holds one directory per Bukkit world on either line, so
 * [directoryOf] is a single expression for both. What survives the unification is exactly the two
 * questions the companion must answer about a world it has NOT loaded yet — does it have files
 * ([hasWorldData]), and what identity do those files claim ([readIdentity]) — plus the CLI's need
 * to know where to put the files in the first place, which travels in the companion's welcome.
 *
 * Constructed directly in tests (MockBukkit implements neither `getWorldPath` nor
 * `getWorldContainer`); [detect] is the production path.
 */
class WorldLayout(val kind: Kind, val worldRoot: File) {

  /** Which of the two on-disk shapes the server uses. See [WorldLayout]. */
  enum class Kind {
    SEPARATE,
    DIMENSION,
  }

  /** The directory holding [worldName]'s files, loaded or not. */
  fun directoryOf(worldName: String): File = File(worldRoot, worldName)

  /**
   * True when [worldName]'s directory holds world files the server can load, false when a refresh
   * would silently GENERATE a world instead of loading the synced one — the failure this answer
   * exists to catch.
   *
   * The marker differs by layout because the layouts genuinely differ: a separate world is defined
   * by its `level.dat`, a dimension directory has none and is defined by its content directories. A
   * world the server itself created and unloaded satisfies this too, on both lines — "has files" is
   * the question, not "was just synced".
   */
  fun hasWorldData(worldName: String): Boolean {
    val dir = directoryOf(worldName)
    return when (kind) {
      Kind.SEPARATE -> File(dir, LEVEL_DATA).isFile || File(dir, LEVEL_DATA_OLD).isFile
      Kind.DIMENSION -> DIMENSION_CONTENT.any { File(dir, it).isDirectory }
    }
  }

  /**
   * The file carrying [worldName]'s persisted world UUID. Present only once the world has been
   * saved at least once — on either line an absent file simply means "no identity claimed yet", and
   * the server mints a fresh UUID on load.
   */
  fun identityFile(worldName: String): File =
      File(directoryOf(worldName), if (kind == Kind.SEPARATE) UID_FILE else METADATA_FILE)

  /**
   * The world UUID [worldName]'s files claim, or null when none is claimed or the claim is
   * unreadable. Callers that need to tell those apart check [identityFile] first — an unreadable
   * identity is a reason to act, an absent one is not.
   */
  fun readIdentity(worldName: String): UUID? {
    val file = identityFile(worldName)
    if (!file.isFile) return null
    return when (kind) {
      Kind.SEPARATE -> readUidDat(file)
      Kind.DIMENSION -> WorldMetadataNbt.readUuid(file)
    }
  }

  /** `uid.dat` is the raw 16 bytes of the UUID, most-significant half first. */
  private fun readUidDat(file: File): UUID? =
      try {
        DataInputStream(file.inputStream().buffered()).use { UUID(it.readLong(), it.readLong()) }
      } catch (_: IOException) {
        null // truncated or unreadable — the caller treats that as "must not be handed to Paper"
      }

  companion object {
    /**
     * Reads the layout off the running server, or null when no world is loaded yet and there is
     * therefore nothing to read it from.
     *
     * The primary world's own directory is the whole signal, and it needs no version check:
     * `World#getWorldPath` exists on both lines and points at the directory that world's files
     * actually live in. On the separate layout that directory sits directly in the world container;
     * on the dimension layout it sits four levels below it. Comparing the two is the difference.
     */
    fun detect(server: Server): WorldLayout? =
        of(primaryWorldDir(server) ?: return null, server.worldContainer)

    /** [detect]'s decision, over the two paths it reads — the seam tests drive. */
    internal fun of(primaryWorldDir: File, worldContainer: File): WorldLayout? {
      val worldRoot = primaryWorldDir.absoluteFile.parentFile ?: return null
      val kind = if (sameDirectory(worldRoot, worldContainer)) Kind.SEPARATE else Kind.DIMENSION
      return WorldLayout(kind, worldRoot)
    }

    /**
     * Canonical comparison so a symlinked or relatively-specified server root can't read as a
     * different directory.
     */
    private fun sameDirectory(a: File, b: File): Boolean = a.normalized() == b.normalized()

    private const val LEVEL_DATA = "level.dat"
    private const val LEVEL_DATA_OLD = "level.dat_old"
    private const val UID_FILE = "uid.dat"
    private const val METADATA_FILE = "data/paper/metadata.dat"

    /**
     * The directories a dimension's own data lives in. `region`/`entities`/`poi` are Paper's own
     * dimension-directory names (the set its legacy importer moves); `data` holds the per-dimension
     * saved data — world-gen settings, game rules, and the world identity — that a dimension has
     * even before a single chunk is written.
     */
    private val DIMENSION_CONTENT = listOf("region", "entities", "poi", "data")
  }
}

/**
 * The two world directories a CLI needs in order to place world files where THIS server will read
 * them, published in the companion's welcome. Mirror of the CLI's `ServerWorldPaths` — same JSON
 * shape, no cross-module dependency.
 *
 * [worldRoot] holds one directory per Bukkit world, so a world named `devworld` belongs at
 * `<worldRoot>/devworld` on either Paper line. [primaryWorldDir] is the primary world's own
 * directory, which is NOT `<worldRoot>/<level-name>` on the dimension layout (it is
 * `<worldRoot>/overworld`, the dimension's path, while the world is still named after the level) —
 * the reason it is published rather than derived.
 */
data class WorldPaths(val worldRoot: String, val primaryWorldDir: String) {
  companion object {
    /** Reads both paths off [server], or null when no world is loaded to read them from. */
    fun detect(server: Server): WorldPaths? =
        of(primaryWorldDir(server) ?: return null, server.worldContainer)

    /**
     * [detect]'s decision, over the two paths it reads — the seam tests drive, mirroring the one
     * [WorldLayout] already has. Without it nothing checks the pairing, and swapping the two
     * strings would ship a welcome that puts every synced world in the wrong place.
     */
    internal fun of(primaryWorldDir: File, worldContainer: File): WorldPaths? {
      val layout = WorldLayout.of(primaryWorldDir, worldContainer) ?: return null
      return WorldPaths(layout.worldRoot.path, primaryWorldDir.path)
    }
  }
}

/**
 * The directory the server's primary world keeps its files in — the one path both world-layout
 * questions are answered from. `World#getWorldPath` exists on both Paper lines and is the only
 * accessor that stays honest across them: `getWorldFolder` is a default method over it, and the
 * world container it used to sit directly inside no longer holds worlds on 26.x.
 *
 * Normalised, because Paper resolves it against the working directory and hands back things like
 * `/srv/./world/dimensions/minecraft/overworld`. That path works, but it is also the one quoted in
 * the CLI's sync target and in the refresh guard's failure message, where a `.` in the middle reads
 * as a bug. Falls back to the plain absolute form if the filesystem can't resolve it.
 */
private fun primaryWorldDir(server: Server): File? =
    server.worlds.firstOrNull()?.worldPath?.toFile()?.normalized()

/**
 * The canonical form of this path, falling back to the plain absolute form when the filesystem
 * cannot resolve it — a path that can't be canonicalized still answers every question asked of it
 * here, so failing would be worse than approximating.
 */
internal fun File.normalized(): File =
    try {
      canonicalFile
    } catch (_: IOException) {
      absoluteFile
    }
