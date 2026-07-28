# 0008 — World layout is a server-reported fact, not a CLI assumption (protocol v6)

**Status:** Accepted
**Date:** 2026-07-27

## Context

The world-refresh primitive (ADR 0007) was built and measured against Paper
1.21.11, where a Bukkit world is a directory: `<serverRoot>/<name>/`, holding
`level.dat`, `region/`, and a `uid.dat` carrying the world's UUID. Every
on-disk fact the primitive needed followed from that one shape — the CLI synced
to `<serverRoot>/<name>`, the companion's pre-flight guard proved a world was
synced by looking for `level.dat`, its collision resolver read `uid.dat`, and
the warmup deleted `<serverRoot>/paperplane_warmup`.

**Paper 26.x moved all of it.** A Bukkit world is now a dimension directory
inside the ONE level: `<serverRoot>/<level>/dimensions/<namespace>/<world>/`,
holding `region/` and `data/`. There is no per-world `level.dat` — the level's
single one lives two levels up and belongs to no one world — and `uid.dat` is
gone, replaced by `data/paper/metadata.dat`, an NBT saved-data file. Four
assumptions, all wrong at once, and the `WorldRefreshE2ETest` failure that
surfaced it named only the first.

Three things made this more than a path fix.

**Paper's own legacy importer hides the break for exactly one call.** When
`createWorld(name)` finds a legacy directory at `<serverRoot>/<name>` with a
`level.dat`, `LegacyCraftBukkitWorldMigration` *moves* its contents into the
dimension directory and deletes the source. So the first refresh of a
wrongly-synced world succeeds — and the second fails with "no world files",
pointing at a directory Paper itself removed. The importer is not a
compatibility layer to lean on either: its `mergeMove` throws
`Refusing to overwrite existing migrated file` the moment the destination
already has that content, so it cannot run twice for one world.

**The identity failure got quieter, not louder.** On `≤ 1.21.x`, a world cloned
from a still-loaded one carries its `uid.dat` and Bukkit refuses the load —
`createWorld` returns null with only a console line. Paper 26.x performs no
UUID uniqueness check at all: the clone loads, and two worlds answer to one
identity, so `Bukkit.getWorld(uuid)` resolves to whichever the server iterates
first. The failure mode ADR 0007 named as hard-won did not go away with
`uid.dat`; it went from visible-but-terse to invisible.

**The companion is one jar for both lines.** It compiles against paper-api
1.21.11 and must load on 26.x (ADR: the repo stays on Java 21 bytecode for this
reason), so the answer cannot be "detect the version and branch on it" with
26.x-only API calls.

## Decision

**One concept — where a world's files are — resolved once, on the server, and
published to the CLI.**

`WorldLayout` is the companion's single home for every on-disk world
assumption. It carries a `Kind` (`SEPARATE` / `DIMENSION`) and a `worldRoot`:
the directory that holds one directory per Bukkit world on either line. That
unification is what keeps the rest of the companion layout-free —
`directoryOf(name)` is one expression, and only two questions survive as
per-layout: does a world have files (`level.dat` versus the dimension's own
content directories), and what identity do they claim (`uid.dat` versus
`data/paper/metadata.dat`).

**Detection reads the primary world's own directory, not the Paper version.**
`World#getWorldPath` exists on both lines and points at where that world's
files actually live; on the separate layout it sits directly inside
`Server#getWorldContainer`, on the dimension layout four levels below. That
comparison *is* the layout question, needs no reflection, and cannot drift out
of step with Paper's own path resolution the way a version table would.

**The CLI is told, never guesses.** The welcome gains `worldPaths`
(`worldRoot` + `primaryWorldDir`) — protocol v6. The CLI resolves every sync
target through it. `primaryWorldDir` is published rather than derived because
it is *not* `worldRoot/<world name>` on 26.x: the primary world is named after
the level (`world`) while its files live in the overworld dimension's directory
(`overworld`).

Two rejected alternatives:

- **A CLI-side resolver that probes the filesystem.** Cheap, and it would work
  offline. It also makes the layout rule exist twice, in two modules that share
  no code, each able to be right while the other is wrong — the exact shape of
  bug the repo's captured-real-fixtures standard exists to prevent. The server
  is the only party that cannot be wrong about this.
- **Letting Paper's legacy importer keep doing the conversion.** It is
  single-shot by construction (see above), lossy relative to a real sync, and
  named `Legacy` by its authors. Building on a migration path is building on
  something whose stated purpose is to be removed.

**The refreshed world's UUID goes on the wire.** `worldReport` carries
`worldUuid`. The collision this guards against is now silent server-side, and
an invariant nothing outside the server can observe is an invariant nobody can
test.

## Consequences

- The world primitives pass against real Paper 26.1.2 **and** 1.21.11 from one
  companion jar. `WorldRefresherTest` runs every case against both layouts, so
  a fix for one line that breaks the other fails in unit tests rather than in
  the only E2E anyone remembers to run.
- **The warmup world was leaking on 26.x, and no test could see it.** Its
  cleanup deleted `<serverRoot>/paperplane_warmup` while the real directory was
  `<level>/dimensions/minecraft/paperplane_warmup`; the E2E asserted on the same
  wrong path, so it passed by watching a location nothing ever creates. Both now
  resolve through the layout — an assertion derived from the same source of
  truth as the behaviour, which is the only kind that could have caught this.
- **A refreshed world keeps a stable UUID on 26.x too**, verified against a
  live server: three consecutive refreshes of one world reported one identity,
  while a second clone of the same source world got its own. Deleting the
  identity file on a genuine collision remains the whole mechanism; the file it
  deletes is now layout-dependent.
- **The companion hand-parses NBT.** Reading `data/paper/metadata.dat` means
  reading a saved-data file with no compile-time access to Paper's NBT classes
  on either line. `WorldMetadataNbt` walks to `data.uuid` and skips everything
  else, and is pinned by a golden test against a `metadata.dat` captured from a
  real 26.1.2 server. The cost is a small parser owned here; the alternative
  was NMS reflection that would break on a signature change instead of
  degrading to "no identity claimed".
- **Byte-comparing identity files was rejected** as a way to dodge the parser.
  It unifies both layouts for free and is correct for the clone case, but it
  can only *miss* collisions — never false-positive — and a missed collision is
  precisely the silent aliasing this ADR exists to prevent.
- **The guard's meaning shifted slightly on 26.x** and is worth stating: it
  asks "does this world have files", not "was this world just synced". A world
  the server itself created and unloaded satisfies it on both lines. What it
  still catches is the failure that matters — a refresh for a world that was
  never placed, which Paper would answer by *generating* an empty one.
- Protocol v6 makes an old companion jar fail with the actionable "rebuild"
  error rather than answering world requests from a layout the CLI cannot
  interpret. The CLI reads the version off the **discovery file**, before it
  dials: a mismatched companion validates the hello itself and closes the
  connection without replying, so a check that waited for the welcome would see
  only EOF, treat it as transient, and retry into a full dial timeout.
- **`ServerSync` needed no change**, and that is worth recording rather than
  assuming: it identifies world directories by `level.dat`, which on 26.x
  selects the level directory — so one clone carries every dimension instead of
  one clone per top-level world. Both are whole-server syncs. `cleanupStale`'s
  `session.lock` sweep is likewise still correct, because the level keeps its
  lock at its root.
