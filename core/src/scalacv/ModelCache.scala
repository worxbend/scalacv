package scalacv

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.{Files, LinkOption, Path, StandardCopyOption, StandardOpenOption}
import java.util.concurrent.locks.ReentrantLock

import scala.util.Using

/** Fixed-size coordination, independent of the number of roots, models or callers. */
private[scalacv] object ModelCache:
  /** In-JVM lock stripes, and the most persistent lock files one cache root holds in `.locks`. */
  private[scalacv] val StripeCount = 64
  private val locks = Array.fill(StripeCount)(new ReentrantLock())

  /** The layout component that namespaces content-addressed entries under a cache root. */
  private val DigestDirectory = "sha256"

  /** Where the entry for `digest`/`fileName` lives under `root`: `root/sha256/<digest>/<fileName>`. */
  def entry(root: Path, digest: String, fileName: String): Path =
    root.resolve(DigestDirectory).resolve(digest).resolve(fileName)

  def checkInterrupted(): Unit =
    if Thread.currentThread().isInterrupted then throw new InterruptedException("model fetch interrupted")

  /** Fail closed if atomic replacement is unsupported: never delete/copy over the old entry. The caller owns
    * the temporary file and removes it on failure. Atomic visibility is not crash durability (no fsync).
    */
  def publish(tmp: Path, target: Path): Path =
    checkInterrupted()
    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)

  private def directory(path: Path): Path =
    rejectLink(path)
    Files.createDirectories(path): Unit
    rejectLink(path)
    path

  private def rejectLink(path: Path): Unit =
    if Files.isSymbolicLink(path) then
      throw IOException(s"symbolic links are not allowed inside the model cache: $path")

  /** The persistent lock file in `.locks` that guards `digest`; the in-JVM stripe follows from its path. */
  private[scalacv] def lockFileName(digest: String): String =
    s"${Math.floorMod(digest.hashCode, StripeCount)}.lock"

  def withLock[A](root: Path, digest: String, fileName: String)(body: Path => A): A =
    checkInterrupted()
    val canonicalRoot = Files.createDirectories(root).toRealPath()
    val lockDirectory = directory(canonicalRoot.resolve(".locks"))
    val lockPath = lockDirectory.resolve(lockFileName(digest))
    val local = locks(Math.floorMod(lockPath.hashCode, StripeCount))
    local.lockInterruptibly()
    try
      rejectLink(lockPath)
      Using.resource(
        FileChannel
          .open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
      ): channel =>
        Using.resource(channel.lock()): _ =>
          val target = entry(canonicalRoot, digest, fileName)
          val digestDirectory = target.getParent
          directory(digestDirectory.getParent): Unit
          directory(digestDirectory): Unit
          rejectLink(target)
          body(target)
    finally local.unlock()
