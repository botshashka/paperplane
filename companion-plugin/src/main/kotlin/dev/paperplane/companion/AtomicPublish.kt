package dev.paperplane.companion

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

private const val MOVE_ATTEMPTS = 20
private const val MOVE_RETRY_DELAY_MS = 25L

/**
 * Publishes [content] to [target] so that a concurrent reader can only ever observe the file as
 * absent or complete — never half-written. Creates [target]'s parent directory when absent.
 *
 * Every companion→CLI file is *polled* by the CLI, which makes a plain `writeText` a race:
 * `FileOutputStream` truncates the file before it writes the bytes, so a poll landing in that
 * window reads an existing-but-empty file — measured at ~2% of publishes against a tight poll loop
 * on macOS. Writing to a sibling temp and renaming into place makes the publish a single
 * directory-entry swap, which no reader can observe half-done.
 *
 * The temp sibling has a fixed name, so a JVM killed mid-write leaves at most one stale file that
 * the next publish overwrites; the `finally` clears it whenever the process survives the move.
 *
 * [move] exists as a test seam for the retry below and is never passed in production.
 */
internal fun publishAtomically(
    target: File,
    content: String,
    move: (Path, Path) -> Unit = ::renameIntoPlace,
) {
  // absoluteFile so parentFile is always present: File("x").parentFile is null, which would put the
  // temp — and therefore the publish — in the process working directory.
  val dst = target.absoluteFile
  dst.parentFile.mkdirs()
  val tmp = File(dst.parentFile, "${dst.name}.tmp")
  try {
    tmp.writeText(content)
    moveWithRetry(tmp.toPath(), dst.toPath(), move)
  } finally {
    tmp.delete()
  }
}

/**
 * The rename, retried for up to ~half a second.
 *
 * On Windows a rename fails with `AccessDeniedException` while any handle is open on either path
 * without `FILE_SHARE_DELETE` — confirmed on CI, where POSIX renames straight over an open reader
 * and Windows refuses. In practice the contended handle is the temp we just closed, sampled by a
 * virus scanner or indexer; the target is normally absent at publish time, since the CLI deletes
 * both files before launching the server. Without a retry, such a scanner makes the companion fail
 * to enable, which is a worse outcome than the torn read this whole helper exists to prevent.
 *
 * The budget bounds it: a handle that outlives the retries still fails the publish. That is the
 * right trade — the readers here open small files briefly, so a holder lasting half a second means
 * something is wrong that silently waiting longer would only hide.
 */
private fun moveWithRetry(src: Path, dst: Path, move: (Path, Path) -> Unit) {
  repeat(MOVE_ATTEMPTS - 1) {
    try {
      move(src, dst)
      return
    } catch (_: FileSystemException) {
      Thread.sleep(MOVE_RETRY_DELAY_MS)
    }
  }
  // The last attempt propagates: a failure that outlives the retries isn't transient.
  move(src, dst)
}

/**
 * One rename, atomic where the filesystem supports it.
 *
 * The fallback branch is deliberately untested: no real filesystem reachable from CI rejects
 * `ATOMIC_MOVE` for a same-directory rename, so covering it would mean adding a synthetic
 * `FileSystemProvider` dependency for one line. It cannot tear — the temp is a sibling, so this
 * stays a same-volume rename rather than a copy, and a reader still sees the old file or the new
 * one. The CLI's `atomicMoveOrFallback` carries the identical shape.
 */
private fun renameIntoPlace(src: Path, dst: Path) {
  try {
    Files.move(
        src,
        dst,
        StandardCopyOption.ATOMIC_MOVE,
        StandardCopyOption.REPLACE_EXISTING,
    )
  } catch (_: AtomicMoveNotSupportedException) {
    Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING)
  }
}
