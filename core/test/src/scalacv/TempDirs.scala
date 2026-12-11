package scalacv

import java.nio.file.{FileSystemException, Files, Path}
import java.util.{Comparator, Locale}

import scala.jdk.CollectionConverters.*
import scala.util.Using

/** Temp directories that are really deleted, contents included.
  *
  * `File.deleteOnExit` on a directory is a no-op once anything has been written into it, so suites that
  * relied on it left a directory per test behind. Both forms here delete recursively, deepest entry first so
  * each directory is empty by the time it is removed. `Files.walk` holds a directory handle until its stream
  * is closed, hence the `Using`; it does not follow symlinks, so a link is removed as a link and its target
  * is left alone.
  */
object TempDirs:

  /** Runs `body` against a fresh directory and deletes the directory, recursively, when `body` ends. */
  def withTempDirectory[A](prefix: String)(body: Path => A): A =
    val dir = Files.createTempDirectory(prefix)
    Cleanup.releasingAfter(deleteRecursively(dir))(body(dir))

  /** Runs `body` against a fresh empty temp file and deletes the file when `body` ends. A deletion failure is
    * suppressed onto a failing body rather than masking it.
    */
  def withTempFile[A](prefix: String, suffix: String)(body: Path => A): A =
    val file = Files.createTempFile(prefix, suffix)
    Cleanup.releasingAfter(Files.deleteIfExists(file): Unit)(body(file))

  /** Runs `body` against a fresh temp file holding `bytes` and deletes the file when `body` ends. The bytes
    * are written inside the managed scope, so a failed write still deletes the file.
    */
  def withTempFile[A](prefix: String, suffix: String, bytes: Array[Byte])(body: Path => A): A =
    withTempFile(prefix, suffix)(file => body(Files.write(file, bytes)))

  /** Creates `link` pointing at `target`, or skips the calling test where the filesystem or the account
    * cannot make symbolic links (FAT, Windows without the privilege). Any other failure is a real error and
    * propagates.
    */
  def symbolicLink(link: Path, target: Path)(using munit.Location): Path =
    try Files.createSymbolicLink(link, target)
    catch
      case _: UnsupportedOperationException =>
        munit.Assertions.assume(false, "symbolic links are unsupported by this filesystem")
        link
      case error: FileSystemException if symlinksUnavailable(error) =>
        munit.Assertions.assume(false, s"symbolic links are unavailable: ${error.getReason}")
        link

  private def symlinksUnavailable(error: FileSystemException): Boolean =
    Option(error.getReason).exists: reason =>
      val lower = reason.toLowerCase(Locale.ROOT)
      lower.contains("not supported") || lower.contains("privilege is not held")

  /** Deletes `dir` and everything under it. Every entry is attempted even after one deletion fails; the
    * highest-ranked failure then propagates.
    */
  def deleteRecursively(dir: Path): Unit =
    val deepestFirst =
      Using.resource(Files.walk(dir))(_.sorted(Comparator.reverseOrder[Path]()).iterator.asScala.toList)
    Cleanup.releaseAll(deepestFirst)(path => Files.deleteIfExists(path): Unit)

/** One temp root per suite, deleted recursively once the suite has run.
  *
  * For suites whose helpers hand a directory back rather than taking a body: each call makes a fresh
  * subdirectory of the root, so tests stay isolated, and the whole tree goes in `afterAll`.
  */
trait SuiteTempDirectories extends munit.FunSuite:

  private val suiteRoot: Path = Files.createTempDirectory("scalacv-suite-")

  /** A fresh directory under this suite's root; it is deleted with the root after the suite. */
  protected def suiteTempDirectory(prefix: String): Path = Files.createTempDirectory(suiteRoot, prefix)

  override def afterAll(): Unit =
    try TempDirs.deleteRecursively(suiteRoot)
    finally super.afterAll()
