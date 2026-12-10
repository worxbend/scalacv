package scalacv

import java.nio.file.{Files, Path}
import java.util.Comparator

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
    try body(dir)
    finally deleteRecursively(dir)

  /** Deletes `dir` and everything under it. */
  def deleteRecursively(dir: Path): Unit =
    Using.resource(Files.walk(dir))(
      _.sorted(Comparator.reverseOrder[Path]()).forEach(Files.deleteIfExists(_): Unit)
    )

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
