package dev.paperplane.companion

import dev.paperplane.companion.WorldLayout.Kind
import dev.paperplane.companion.WorldMetadataNbtTest.MetadataNbt
import java.io.DataOutputStream
import java.io.File
import java.util.UUID
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.ServerMock

/**
 * Drives [WorldRefresher] directly against MockBukkit, once per Paper world layout — the guard, the
 * identity collision, and the warmup cleanup all read different files on each, and a suite that
 * exercised only one would stay green while the companion looked at paths the other line never
 * creates.
 *
 * The world root is a temp dir the tests populate with (fake) world files; whether a world "has
 * files" is a filename question the refresher delegates to [WorldLayout], and actually reading
 * region data is the server's job, exercised by the real-server E2E.
 */
class WorldRefresherTest {

  @TempDir lateinit var serverRoot: File

  private lateinit var server: ServerMock
  private lateinit var plugin: JavaPlugin

  @BeforeEach
  fun setUp() {
    server = MockBukkit.mock()
    plugin = MockBukkit.createMockPlugin("PaperPlane")
  }

  @AfterEach
  fun tearDown() {
    MockBukkit.unmock()
  }

  // ── layout fixtures ─────────────────────────────────────────────────

  /**
   * The directory holding one directory per world on [kind]: the server root itself before 26.x,
   * the primary level's dimension directory on it.
   */
  private fun worldRoot(kind: Kind): File =
      when (kind) {
        Kind.SEPARATE -> serverRoot
        Kind.DIMENSION -> File(serverRoot, "world/dimensions/minecraft").apply { mkdirs() }
      }

  private fun layout(kind: Kind) = WorldLayout(kind, worldRoot(kind))

  private fun refresher(
      kind: Kind,
      createWorld: (WorldCreator) -> World? = { it.createWorld() },
      unloadWorld: (World, Boolean) -> Boolean = { w, save -> server.unloadWorld(w, save) },
  ) = WorldRefresher(plugin, layout(kind), createWorld, unloadWorld)

  /** Writes whatever makes [name] read as a synced world on [kind]. */
  private fun createWorldFiles(kind: Kind, name: String) {
    val dir = File(worldRoot(kind), name)
    when (kind) {
      Kind.SEPARATE -> {
        dir.mkdirs()
        File(dir, "level.dat").writeText("level")
      }
      Kind.DIMENSION -> File(dir, "region").mkdirs()
    }
  }

  /** Writes [name]'s persisted world identity in whatever form [kind] stores it. */
  private fun writeIdentity(kind: Kind, name: String, uuid: UUID) {
    val file = identityFile(kind, name)
    file.parentFile.mkdirs()
    when (kind) {
      Kind.SEPARATE ->
          DataOutputStream(file.outputStream()).use {
            it.writeLong(uuid.mostSignificantBits)
            it.writeLong(uuid.leastSignificantBits)
          }
      Kind.DIMENSION -> file.writeBytes(MetadataNbt.bytes(uuid))
    }
  }

  private fun identityFile(kind: Kind, name: String) = layout(kind).identityFile(name)

  private fun warmupDir(kind: Kind) = File(worldRoot(kind), WorldRefresher.WARMUP_WORLD_NAME)

  // ── detection off a live server ─────────────────────────────────────

  @Test
  fun `a server with no world loaded has no layout and no paths to report`() {
    // Both production entry points read the layout off the primary world, so "no world yet" has to
    // answer null rather than throw — this runs inside plugin enable, where a throw disables the
    // companion and takes the whole dev loop with it.
    assertNull(WorldLayout.detect(server))
    assertNull(WorldPaths.detect(server))
  }

  // ── refresh guards ──────────────────────────────────────────────────

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `a blank world name is refused`(kind: Kind) {
    val outcome = refresher(kind).refresh("")
    assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
  }

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `the server's default world cannot be refreshed`(kind: Kind) {
    server.addSimpleWorld("world")
    createWorldFiles(kind, "world")

    val outcome = refresher(kind).refresh("world")

    val failed = assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
    assertTrue(
        failed.message.contains("default world"),
        "the refusal must explain the void-only constraint; got: ${failed.message}",
    )
  }

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `a refresh without synced world files is refused, naming the world root`(kind: Kind) {
    val outcome = refresher(kind).refresh("devworld")

    val failed = assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
    assertTrue(
        failed.message.contains("world sync"),
        "the refusal must point at the missing sync; got: ${failed.message}",
    )
    assertTrue(
        failed.message.contains(worldRoot(kind).absolutePath),
        "the refusal must name where it looked; got: ${failed.message}",
    )
  }

  // ── refresh behavior ────────────────────────────────────────────────

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `a first refresh loads the world as a secondary world`(kind: Kind) {
    server.addSimpleWorld("world") // the untouched void default
    createWorldFiles(kind, "devworld")

    val outcome = refresher(kind).refresh("devworld")

    val ok = assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, outcome)
    assertEquals("devworld", ok.worldName)
    assertNotNull(server.getWorld("devworld"), "the world must be loaded")
    assertEquals(
        server.getWorld("devworld")?.uid,
        ok.worldUuid,
        "the outcome must carry the loaded world's identity",
    )
    assertNotNull(server.getWorld("world"), "the default world must be untouched")
  }

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `a refresh works without any default world present`(kind: Kind) {
    createWorldFiles(kind, "devworld")
    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher(kind).refresh("devworld"))
  }

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `a repeat refresh unloads the previous incarnation and loads a fresh one`(kind: Kind) {
    server.addSimpleWorld("world")
    createWorldFiles(kind, "devworld")
    val refresher = refresher(kind)

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher.refresh("devworld"))
    val first = server.getWorld("devworld")
    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher.refresh("devworld"))
    val second = server.getWorld("devworld")

    assertNotNull(second)
    assertNotSame(first, second, "the previous incarnation must have been unloaded")
  }

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `players standing in the previous incarnation are parked at the default spawn`(kind: Kind) {
    val defaultWorld = server.addSimpleWorld("world")
    createWorldFiles(kind, "devworld")
    val refresher = refresher(kind)
    refresher.refresh("devworld")
    val player = server.addPlayer()
    player.teleport(server.getWorld("devworld")!!.spawnLocation)

    val outcome = refresher.refresh("devworld")

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, outcome)
    assertEquals(
        defaultWorld,
        player.location.world,
        "the player must have been parked in the default world so the unload could proceed",
    )
  }

  // ── world identity ──────────────────────────────────────────────────

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `an identity colliding with a loaded world is cleared so a fresh UUID is minted`(kind: Kind) {
    val defaultWorld = server.addSimpleWorld("world")
    createWorldFiles(kind, "devworld")
    writeIdentity(kind, "devworld", defaultWorld.uid) // cloned from the live world — same UUID

    val outcome = refresher(kind).refresh("devworld")

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, outcome)
    assertFalse(
        identityFile(kind, "devworld").exists(),
        "the colliding identity must be removed so the server mints a fresh world UUID",
    )
  }

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `a non-colliding identity is kept — the refreshed world keeps its stable UUID`(kind: Kind) {
    server.addSimpleWorld("world")
    createWorldFiles(kind, "devworld")
    writeIdentity(kind, "devworld", UUID.randomUUID())

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher(kind).refresh("devworld"))
    assertTrue(identityFile(kind, "devworld").exists())
  }

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `an unreadable identity is cleared rather than handed to the server`(kind: Kind) {
    server.addSimpleWorld("world")
    createWorldFiles(kind, "devworld")
    val file = identityFile(kind, "devworld")
    file.parentFile.mkdirs()
    file.writeBytes(byteArrayOf(1, 2, 3)) // truncated on either layout

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher(kind).refresh("devworld"))
    assertFalse(file.exists())
  }

  @ParameterizedTest
  @EnumSource(Kind::class)
  @DisabledOnOs(OS.WINDOWS) // read-only directories don't stop a delete there; see the comment
  fun `a colliding identity that cannot be cleared fails the refresh instead of aliasing`(
      kind: Kind
  ) {
    // The failure this guards is silent: on 26.x the server performs no uniqueness check, so
    // loading anyway comes back a successful-looking Ok over a world that shares another world's
    // UUID, and Bukkit.getWorld(uuid) starts resolving to whichever it finds first. Reporting the
    // refusal is the only way a caller can tell.
    //
    // A read-only parent directory stands in for the real-world cause, which is a Windows file
    // handle held open on the identity file — unreproducible here, identical downstream.
    val defaultWorld = server.addSimpleWorld("world")
    createWorldFiles(kind, "devworld")
    writeIdentity(kind, "devworld", defaultWorld.uid)
    val holder = identityFile(kind, "devworld").parentFile
    assertTrue(holder.setWritable(false), "could not make the identity's directory read-only")

    try {
      val outcome = refresher(kind).refresh("devworld")

      val failed = assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
      assertTrue(
          failed.message.contains("stale identity"),
          "the refusal must name the identity it could not clear; got: ${failed.message}",
      )
      assertNull(
          server.getWorld("devworld"),
          "the aliased world must not have been loaded despite the failure",
      )
    } finally {
      holder.setWritable(true)
    }
  }

  // ── warmup ──────────────────────────────────────────────────────────

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `warmup loads and unloads a throwaway world and deletes its directory`(kind: Kind) {
    val outcome = refresher(kind).warmup()

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, outcome)
    assertNull(
        server.getWorld(WorldRefresher.WARMUP_WORLD_NAME),
        "the warmup world must not stay loaded",
    )
    assertFalse(warmupDir(kind).exists(), "the warmup world's directory must be deleted")
  }

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `warmup clears a leftover directory from a crashed run before loading`(kind: Kind) {
    val leftover = warmupDir(kind)
    File(leftover, "region").mkdirs()
    File(leftover, "region/r.0.0.mca").writeText("stale")

    val outcome = refresher(kind).warmup()

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, outcome)
    assertFalse(leftover.exists())
  }

  // ── Server refusals ─────────────────────────────────────────────────
  // MockBukkit always succeeds, so the refusal branches are only reachable through the
  // createWorld/unloadWorld seams — the same injection WorldSync uses for its clone exec.

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `a refresh whose world the server refuses to load fails with the real cause`(kind: Kind) {
    createWorldFiles(kind, "devworld")

    val outcome = refresher(kind, createWorld = { null }).refresh("devworld")

    val failed = assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
    assertTrue(failed.message.contains("refused to load world 'devworld'"), failed.message)
  }

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `a refresh whose previous incarnation will not unload fails instead of loading a second`(
      kind: Kind
  ) {
    server.addSimpleWorld("world")
    createWorldFiles(kind, "devworld")
    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, refresher(kind).refresh("devworld"))
    val stuck = server.getWorld("devworld")

    val outcome = refresher(kind, unloadWorld = { _, _ -> false }).refresh("devworld")

    val failed = assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
    assertTrue(failed.message.contains("could not unload"), failed.message)
    assertSame(
        stuck,
        server.getWorld("devworld"),
        "a refused unload must leave the previous incarnation in place, not stack a second one",
    )
  }

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `a warmup the server refuses to load fails with the real cause`(kind: Kind) {
    val outcome = refresher(kind, createWorld = { null }).warmup()

    val failed = assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
    assertTrue(failed.message.contains("refused to load the warmup world"), failed.message)
  }

  @ParameterizedTest
  @EnumSource(Kind::class)
  fun `a warmup that loads but will not unload is reported failed, not silently ok`(kind: Kind) {
    val outcome = refresher(kind, unloadWorld = { _, _ -> false }).warmup()

    val failed = assertInstanceOf(WorldRefresher.Outcome.Failed::class.java, outcome)
    assertTrue(failed.message.contains("could not unload the warmup world"), failed.message)
  }

  // ── Deletion retry chain ────────────────────────────────────────────

  /**
   * A refresher whose world "load" also drops a region file into the warmup directory and revokes
   * write on its parent — a file inside a non-writable directory cannot be unlinked, which is the
   * observable shape of Paper's async chunk I/O still holding the tree when the delete runs.
   * MockBukkit creates no directories of its own, so the test writes the tree itself.
   */
  private fun refresherWithUndeletableWarmupDir(kind: Kind, region: File) =
      refresher(
          kind,
          createWorld = { creator ->
            creator.createWorld()!!.also {
              region.mkdirs()
              File(region, "r.0.0.mca").writeText("late write")
              region.setWritable(false)
            }
          },
      )

  @ParameterizedTest
  @EnumSource(Kind::class)
  @DisabledOnOs(OS.WINDOWS) // the setup revokes POSIX write permission to force a delete failure
  fun `a warmup directory that cannot be deleted yet is retried until it goes away`(kind: Kind) {
    val dir = warmupDir(kind)
    val region = File(dir, "region")

    val outcome = refresherWithUndeletableWarmupDir(kind, region).warmup()

    assertInstanceOf(WorldRefresher.Outcome.Ok::class.java, outcome)
    assertTrue(dir.exists(), "the synchronous delete must have failed, arming the retry")

    region.setWritable(true) // the transient condition clears...
    server.scheduler.performTicks(DELETE_RETRY_TICKS) // ...and the scheduled retry runs
    server.scheduler.waitAsyncTasksFinished()

    assertFalse(dir.exists(), "the retry chain must remove the directory once it can")
  }

  @ParameterizedTest
  @EnumSource(Kind::class)
  @DisabledOnOs(OS.WINDOWS)
  fun `a warmup directory that never becomes deletable exhausts the retries without throwing`(
      kind: Kind
  ) {
    val dir = warmupDir(kind)
    val region = File(dir, "region")

    assertInstanceOf(
        WorldRefresher.Outcome.Ok::class.java,
        refresherWithUndeletableWarmupDir(kind, region).warmup(),
    )
    // Far more ticks than the 10 retries need: the chain must terminate, not retry forever.
    server.scheduler.performTicks(DELETE_RETRY_TICKS * 20)
    server.scheduler.waitAsyncTasksFinished()

    assertTrue(dir.exists(), "nothing could delete it — and that is survivable, not fatal")
    region.setWritable(true) // so @TempDir cleanup can run
  }

  private companion object {
    /** Comfortably past one scheduled retry delay (10 ticks). */
    const val DELETE_RETRY_TICKS = 30L
  }
}
