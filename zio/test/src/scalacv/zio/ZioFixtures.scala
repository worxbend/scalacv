package scalacv.zio

import java.nio.file.{Files, Path}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters.*

import _root_.zio.*
import org.opencv.core.Mat

import scalacv.*

/** Scope-owned files and a counting release fake the zio specs share, so every spec builds fixtures one way.
  */
object ZioFixtures:

  /** A temp file owned by the current scope: deleted when the scope closes, pass or fail. */
  def tempFile(prefix: String, suffix: String): ZIO[Scope, Throwable, Path] =
    ZIO.acquireRelease(ZIO.attemptBlocking(Files.createTempFile(prefix, suffix)))(path =>
      nativeFinalizer(Files.deleteIfExists(path): Unit)
    )

  /** A scope-owned 8x8 white PNG. */
  def blankPng(prefix: String): ZIO[Scope, Throwable, Path] =
    tempFile(prefix, ".png").flatMap: path =>
      ZIO.attemptBlocking(Image.blank(8, 8, Scalar.White).write(path.toString)).flatMap(fromCv(_)).as(path)

  /** A `Releasable[Mat]` fake that releases each Mat and records it, the releasing thread and the count. */
  final class CountingMatReleases extends Releasable[Mat]:
    private val mats = new ConcurrentLinkedQueue[Mat]()
    private val threads = new ConcurrentLinkedQueue[String]()
    private val calls = new AtomicInteger()
    def release(mat: Mat): Unit =
      mats.add(mat)
      threads.add(Thread.currentThread().getName)
      calls.incrementAndGet()
      mat.release()
    def count: Int = calls.get
    def allFreed: Boolean =
      mats.asScala.forall(_.empty())
    def allBlocking: Boolean =
      threads.asScala.forall(_.contains("blocking"))
    override def toString: String = s"Releases(threads=$threads)"
