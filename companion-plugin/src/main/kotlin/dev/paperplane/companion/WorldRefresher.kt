package dev.paperplane.companion

import com.google.gson.annotations.SerializedName
import java.io.File
import java.util.UUID
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.WorldType
import org.bukkit.plugin.java.JavaPlugin

/**
 * The companion's secondary-world primitives for the void-only world-refresh pattern: the server's
 * default world is a tiny void world that never changes; the actual dev world is a secondary world
 * the CLI syncs into place and asks this class to (re)load.
 *
 * Every on-disk assumption about where "into place" is, and about what a world's files claim, lives
 * in [WorldLayout] — Paper 26.x moved secondary worlds inside the primary level and replaced
 * `uid.dat` with a saved-data file, and this class runs unchanged on both lines because it never
 * spells either shape out itself.
 *
 * [refresh] is one half of the fresh-server swap sequence — the CLI syncs world files, requests the
 * refresh, and only then host-loads the plugin (world refresh strictly precedes host-load, so
 * `onEnable` can never capture a `World` the refresh is about to invalidate). [warmup] exercises
 * the world-load path once so the first real refresh in a JVM doesn't pay the ~0.4 s JIT-cold
 * penalty (gate-5 finding 5); when to invoke it is the caller's policy.
 *
 * Main-thread confined, like everything the message handler drives.
 */
class WorldRefresher(
    private val plugin: JavaPlugin,
    /**
     * Where this server keeps world files and how it stores world identity — the two things that
     * differ between Paper's world layouts, and the only on-disk facts this class is allowed to
     * assume. Injected rather than detected here so tests can point it at a temp dir on either
     * layout (and because MockBukkit implements neither API [WorldLayout.detect] reads).
     */
    private val layout: WorldLayout,
    /**
     * Loads the world [WorldCreator] describes, or null when the server refuses. Injectable for the
     * same reason [unloadWorld] is: MockBukkit always succeeds, so the refusal branches are
     * unreachable from outside without a seam.
     */
    private val createWorld: (WorldCreator) -> World? = { it.createWorld() },
    /** Unloads a world, false when the server refuses. See [createWorld]. */
    private val unloadWorld: (World, Boolean) -> Boolean = { world, save ->
      plugin.server.unloadWorld(world, save)
    },
) {
  companion object {
    /** The throwaway world [warmup] loads and unloads. */
    const val WARMUP_WORLD_NAME = "paperplane_warmup"

    // Paper's async chunk I/O can still be writing world files when unloadWorld returns, so a
    // one-shot delete can race a late write and leave the directory behind. Retry off-thread.
    private const val DELETE_RETRIES = 10
    private const val DELETE_RETRY_DELAY_TICKS = 10L // 0.5 s

    // Superflat preset with no layers in a void biome: loading it exercises the full chunk
    // pipeline (the JIT warmup that matters) while generating essentially nothing.
    private const val VOID_GENERATOR_SETTINGS = """{"layers": [], "biome": "minecraft:the_void"}"""
  }

  sealed class Outcome {
    abstract val worldName: String
    abstract val durationMs: Long

    /**
     * [reloaded] is true when a previous incarnation was found loaded and unloaded before this load
     * — the difference between a first load and a genuine replacement. It is the only proof of that
     * available across the socket: a refresh deliberately preserves the world's persisted identity
     * (see [resolveIdentityCollision]), so the UUID cannot distinguish the two.
     */
    data class Ok(
        override val worldName: String,
        override val durationMs: Long,
        val reloaded: Boolean,
        /**
         * The loaded world's UUID. Reported because it is otherwise unobservable off-server, and
         * the failure [resolveIdentityCollision] exists to prevent — two worlds coming up claiming
         * one identity — is silent on Paper 26.x. A caller holding these can see a collision; a
         * caller that can't see them has to trust that it didn't happen.
         */
        val worldUuid: UUID,
    ) : Outcome()

    data class Failed(
        override val worldName: String,
        val message: String,
        override val durationMs: Long,
    ) : Outcome()
  }

  /**
   * Loads (or reloads) the secondary world [worldName] from its already-synced directory. A
   * previous incarnation is unloaded first with `save = false` — the synced files are the
   * authoritative state, and letting the stale incarnation save would overwrite them with exactly
   * the world state the refresh exists to replace.
   */
  fun refresh(worldName: String): Outcome {
    val start = System.currentTimeMillis()
    fun failed(message: String) =
        Outcome.Failed(worldName, message, System.currentTimeMillis() - start)

    val defaultWorld = plugin.server.worlds.firstOrNull()
    val previous = plugin.server.getWorld(worldName)
    prepareForLoad(worldName, defaultWorld, previous)?.let {
      return failed(it)
    }
    val loaded =
        createWorld(WorldCreator(worldName))
            ?: return failed("the server refused to load world '$worldName'")
    plugin.logger.info("Refreshed world '$worldName'")
    return Outcome.Ok(
        worldName,
        System.currentTimeMillis() - start,
        reloaded = previous != null,
        worldUuid = loaded.uid,
    )
  }

  /**
   * Everything that must hold, or be cleared, before [worldName] can be loaded: the request is
   * well-formed, any previous incarnation is unloaded, and no other world still claims its
   * identity. Returns the reason it can't proceed, or null when the load may go ahead.
   */
  private fun prepareForLoad(worldName: String, defaultWorld: World?, previous: World?): String? {
    refreshGuardFailure(worldName, defaultWorld?.name)?.let {
      return it
    }
    if (previous != null) {
      // Unload refuses while players stand in the world; parking them at the default spawn is the
      // mechanical minimum. Where players should actually end up is presentation-time policy that
      // lives with the transfer machinery, not here.
      val parkAt = defaultWorld?.spawnLocation
      if (parkAt != null) {
        for (player in previous.players) player.teleport(parkAt)
      }
      if (!unloadWorld(previous, false)) {
        return "could not unload the previous incarnation of '$worldName'"
      }
    }
    return resolveIdentityCollision(worldName)
  }

  /**
   * A world directory cloned from a still-loaded world carries that world's persisted identity, so
   * the clone would come up claiming a UUID another world already holds. Deleting the copy's
   * identity file makes the server mint a fresh UUID for the new incarnation; done only on a
   * genuine collision (or an unreadable file) so an ordinary refresh keeps its stable world UUID.
   *
   * The consequence of NOT doing this differs by Paper line, and 26.x is the worse of the two:
   * - `≤ 1.21.x` refuses the load outright — `createWorld` returns null with only a console line.
   * - `26.x` performs no uniqueness check at all and loads the world with the duplicate UUID, so
   *   `Bukkit.getWorld(uuid)` starts resolving to whichever incarnation it finds first. A refusal
   *   is at least visible; silent aliasing is not, which is why this stays a pre-flight step rather
   *   than something inferred from a failed load.
   *
   * Returns the reason the collision could not be cleared, or null when the world is safe to load.
   * A delete that fails — an open handle on Windows, a read-only file — has to abort the refresh:
   * loading anyway on 26.x produces exactly the silent aliasing above, reported as a successful
   * [Outcome.Ok] that nothing downstream can tell apart from a clean load.
   */
  private fun resolveIdentityCollision(worldName: String): String? {
    val identityFile = layout.identityFile(worldName)
    if (!identityFile.isFile) return null
    // Unreadable claims are cleared too: the server would either trip over the file or invent a
    // UUID behind it, and neither is worth preserving over a fresh identity.
    val uuid = layout.readIdentity(worldName)
    if (uuid != null && plugin.server.getWorld(uuid) == null) return null
    if (!identityFile.delete() && identityFile.isFile) {
      return "could not clear world '$worldName's stale identity at ${identityFile.absolutePath}"
    }
    return null
  }

  /** The reason [worldName] can't be refreshed at all, or null when the request is well-formed. */
  private fun refreshGuardFailure(worldName: String, defaultWorldName: String?): String? =
      when {
        worldName.isBlank() -> "worldRefresh needs a worldName"
        worldName == defaultWorldName ->
            "'$worldName' is the server's default world, which Bukkit cannot unload — " +
                "the dev world must load under a different name than the server's level-name"
        !layout.hasWorldData(worldName) ->
            "no world files for '$worldName' in ${layout.worldRoot.absolutePath} — " +
                "world sync must complete before the refresh"
        else -> null
      }

  /**
   * Loads and unloads a throwaway void world, then deletes its directory. Pays the once-per-JVM
   * JIT/classload cost of the chunk pipeline (~0.4 s, gate-5 finding 5) so the session's first real
   * refresh doesn't.
   */
  fun warmup(): Outcome {
    val start = System.currentTimeMillis()
    // On the dimension layout this is a directory INSIDE the live level, not a sibling of it —
    // resolving it through the layout is what stops the warmup world silently accumulating there.
    val dir = layout.directoryOf(WARMUP_WORLD_NAME)
    dir.deleteRecursively() // a leftover from a crashed run must not be loaded as a stale world

    val world =
        createWorld(
            WorldCreator(WARMUP_WORLD_NAME)
                .type(WorldType.FLAT)
                .generatorSettings(VOID_GENERATOR_SETTINGS)
                .generateStructures(false)
        )
            ?: return Outcome.Failed(
                WARMUP_WORLD_NAME,
                "the server refused to load the warmup world",
                System.currentTimeMillis() - start,
            )
    val unloaded = unloadWorld(world, false)
    if (!dir.deleteRecursively()) retryDeleteAsync(dir, DELETE_RETRIES)
    if (!unloaded) {
      return Outcome.Failed(
          WARMUP_WORLD_NAME,
          "could not unload the warmup world",
          System.currentTimeMillis() - start,
      )
    }
    return Outcome.Ok(
        WARMUP_WORLD_NAME,
        System.currentTimeMillis() - start,
        reloaded = false,
        worldUuid = world.uid,
    )
  }

  /**
   * Deletion retry chain for the warmup directory: Paper's async chunk I/O may drop a late file
   * into it after unload, resurrecting the tree the synchronous delete just removed. Best-effort —
   * a directory that survives every retry is harmless (nothing references it) and is cleared by the
   * next [warmup].
   */
  private fun retryDeleteAsync(dir: File, attemptsLeft: Int) {
    if (attemptsLeft <= 0) {
      plugin.logger.fine("Warmup world directory not fully deleted: ${dir.absolutePath}")
      return
    }
    plugin.server.scheduler.runTaskLaterAsynchronously(
        plugin,
        Runnable { if (!dir.deleteRecursively()) retryDeleteAsync(dir, attemptsLeft - 1) },
        DELETE_RETRY_DELAY_TICKS,
    )
  }
}

/** Mirror of the CLI's `WorldRefreshRequest` — same JSON shape, no cross-module dependency. */
data class HostWorldRefreshRequest(val requestId: String = "", val worldName: String = "")

/** Mirror of the CLI's `WorldWarmupRequest`. */
data class HostWorldWarmupRequest(val requestId: String = "")

/** Mirror of the CLI's `WorldOpStatus`; serialized as the lowercase wire values. */
enum class HostWorldOpStatus {
  @SerializedName("ok") OK,
  @SerializedName("failed") FAILED,
}

/** Which world primitive a `worldReport` answers. Mirror of the CLI's `WorldOp`. */
enum class HostWorldOp {
  @SerializedName("refresh") REFRESH,
  @SerializedName("warmup") WARMUP,
}

/**
 * Mirror of the CLI's `WorldReport`, sent as a `worldReport` message. Answers both world
 * primitives, discriminated by [op]; [requestId] echoes the request so the CLI's waiter can discard
 * stale answers. [durationMs] is the companion-side cost of the world operation (the CLI times its
 * own wall clock separately, like the load path). [reloaded] is true when the refresh unloaded a
 * previous incarnation before loading — the CLI's only handle on whether a repeat refresh really
 * replaced the world rather than silently no-op'ing.
 */
data class HostWorldReport(
    val requestId: String,
    val status: HostWorldOpStatus,
    val op: HostWorldOp,
    val worldName: String,
    val durationMs: Long,
    val reloaded: Boolean = false,
    /**
     * The loaded world's UUID as a string; absent on a failure. See [WorldRefresher.Outcome.Ok].
     */
    val worldUuid: String? = null,
    val message: String? = null,
)
