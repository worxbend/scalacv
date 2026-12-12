package scalacv.zio

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}

import scala.jdk.CollectionConverters.*

import _root_.zio.*
import _root_.zio.test.*
import org.opencv.core.{CvType, Mat, Scalar}
import org.opencv.videoio.VideoCapture

import scalacv.*

object OwnershipSpec extends ZIOSpecDefault:
  import ZioFixtures.CountingMatReleases

  // Real native decode buffer / clone path, deterministic source, injected decoder fault and dropped reads.
  private final class Capture(failAt: Option[Int], dropAt: Set[Int] = Set.empty) extends VideoCapture:
    private val reads = new AtomicInteger(0)
    private val mode = new AtomicBoolean(true)
    val restoredOn = new AtomicReference[String]("")
    override def isOpened: Boolean = true
    override def getExceptionMode: Boolean = mode.get
    override def setExceptionMode(value: Boolean): Unit =
      mode.set(value)
      if value then restoredOn.set(Thread.currentThread().getName)
    override def read(target: Mat): Boolean =
      val current = reads.incrementAndGet()
      if failAt.contains(current) then throw IllegalStateException("decode")
      if current > 4 || dropAt.contains(current) then false
      else
        target.create(8, 8, CvType.CV_8UC1)
        Mats.fill(target, Scalar(current.toDouble))
        true

  private def capture(failAt: Option[Int]): ZIO[Scope, Throwable, Capture] =
    acquireRelease(new Capture(failAt))

  private def droppingCapture(dropAt: Set[Int]): ZIO[Scope, Throwable, Capture] =
    acquireRelease(new Capture(failAt = None, dropAt))

  override def spec: Spec[TestEnvironment & Scope, Any] = suite("zio native ownership")(
    test("useZIO waits through suspension and releases exactly once on the blocking executor") {
      val releases = new CountingMatReleases
      for
        _ <- loadNatives
        owner <- ZIO.attemptBlocking(Managed(Mat(8, 8, CvType.CV_8UC1))(using releases))
        rows <- owner.useZIO(m => ZIO.yieldNow *> ZIO.attemptBlocking(m.rows()))
      yield assertTrue(
        rows == 8,
        owner.isReleased,
        releases.count == 1,
        releases.allFreed,
        releases.allBlocking
      )
    },
    test("managedScoped preserves the original release strategy and effect lifetime") {
      val releases = new CountingMatReleases
      for
        _ <- loadNatives
        rows <- ZIO.scoped {
          managedScoped(ZIO.attemptBlocking(Managed(Mat(8, 8, CvType.CV_8UC1))(using releases)))
            .flatMap(m => ZIO.yieldNow *> ZIO.attemptBlocking(m.rows()))
        }
      yield assertTrue(rows == 8, releases.count == 1, releases.allFreed, releases.allBlocking)
    },
    test("scopedZIO in an open scope lends the value and releases it once when the scope closes") {
      val releases = new CountingMatReleases
      for
        _ <- loadNatives
        rows <- ZIO.scoped(Managed(Mat(8, 8, CvType.CV_8UC1))(using releases).scopedZIO.map(_.rows()))
      yield assertTrue(rows == 8, releases.count == 1, releases.allFreed)
    },
    test("a typed acquire failure stays typed and never runs the body") {
      val calls = new AtomicInteger()
      val failedAcquire: IO[String, Managed[String]] = ZIO.fail("acquire")
      for
        used <- useManaged(failedAcquire)(_ => ZIO.succeed(calls.incrementAndGet())).exit
        scoped <- ZIO.scoped(managedScoped(failedAcquire).map(_ => calls.incrementAndGet())).exit
      yield assertTrue(used == Exit.fail("acquire"), scoped == Exit.fail("acquire"), calls.get == 0)
    },
    test("body failure and cleanup defect both survive, cleanup runs once") {
      val count = new AtomicInteger()
      val cleanup = RuntimeException("cleanup")
      val r = new Releasable[String]:
        def release(value: String): Unit =
          count.incrementAndGet()
          throw cleanup
      useManaged(ZIO.succeed(Managed("value")(using r)))(_ => ZIO.yieldNow *> ZIO.fail("body")).exit.map {
        exit =>
          assertTrue(
            count.get == 1,
            exit.causeOption.exists(_.failures.contains("body")),
            exit.causeOption.exists(_.defects.contains(cleanup))
          )
      }
    },
    test("interruption during producer handoff cannot abandon an acquired clone") {
      val releases = new CountingMatReleases
      for
        _ <- loadNatives
        produced <- Promise.make[Nothing, Unit]
        deliver <- Promise.make[Nothing, Unit]
        fiber <- useManaged {
          ZIO
            .attemptBlocking(Managed(Mat(8, 8, CvType.CV_8UC1))(using releases))
            .flatMap(m => produced.succeed(()) *> deliver.await.as(m))
        }(_ => ZIO.never).fork
        _ <- produced.await
        _ <- fiber.interruptFork
        _ <- deliver.succeed(())
        exit <- fiber.await
      yield assertTrue(exit.isInterrupted, releases.count == 1, releases.allFreed, releases.allBlocking)
    },
    test("processFrames reduces live clones and releases before discarded or buffered results") {
      val releases = new CountingMatReleases
      ZIO.scoped {
        for
          _ <- loadNatives
          cap <- capture(failAt = None)
          freedPerElement <- Ref.make(Vector.empty[Boolean])
          rows <- processFrames(cap)(m => ZIO.yieldNow *> ZIO.attemptBlocking(m.rows()))(using releases)
            .tap(_ => freedPerElement.update(_ :+ releases.allFreed))
            .buffer(2)
            .runCollect
          cap2 <- capture(failAt = None)
          _ <- processFrames(cap2)(m => ZIO.attemptBlocking(m.rows()))(using releases)
            .filter(_ => false)
            .runDrain
          observed <- freedPerElement.get
        yield assertTrue(
          rows.toList == List(8, 8, 8, 8),
          observed.size == 4,
          observed.forall(identity),
          releases.count == 8,
          releases.allFreed,
          releases.allBlocking,
          cap.getExceptionMode,
          cap2.getExceptionMode,
          cap.restoredOn.get.contains("blocking"),
          cap2.restoredOn.get.contains("blocking")
        )
      }
    },
    test("processFrames releases on consumer failure and callback construction defect") {
      val releases = new CountingMatReleases
      ZIO.scoped {
        for
          _ <- loadNatives
          cap <- capture(failAt = None)
          body = RuntimeException("body")
          failed <- processFrames(cap)(_ => ZIO.yieldNow *> ZIO.fail(body))(using releases).runDrain.exit
          cap2 <- capture(failAt = None)
          construction = IllegalStateException("construction")
          died <- processFrames(cap2)(_ => throw construction)(using releases).runDrain.exit
        yield assertTrue(
          failed.causeOption.exists(_.failures == List(body)),
          died.causeOption.exists(_.defects == List(construction)),
          releases.count == 2,
          releases.allFreed,
          cap.getExceptionMode,
          cap2.getExceptionMode
        )
      }
    },
    test("frameStream ends at the first dropped read with a bound of one and rides it out with two") {
      ZIO.scoped {
        for
          _ <- loadNatives
          cap <- droppingCapture(dropAt = Set(3))
          strict <- frameStream(cap, 1).map(_.get(0, 0)(0)).runCollect
          cap2 <- droppingCapture(dropAt = Set(3))
          tolerant <- frameStream(cap2, 2).map(_.get(0, 0)(0)).runCollect
        yield assertTrue(strict.toList == List(1.0, 2.0), tolerant.toList == List(1.0, 2.0, 4.0))
      }
    },
    test("decoder failure after a completed frame leaves no abandoned clone") {
      val releases = new CountingMatReleases
      ZIO.scoped {
        for
          _ <- loadNatives
          cap <- capture(failAt = Some(2))
          exit <- processFrames(cap)(m => ZIO.attemptBlocking(m.rows()))(using releases).runCollect.exit
        yield assertTrue(
          // The capture's read throws on the blocking pool, so the decoder failure is typed, not a defect.
          exit.causeOption.exists(_.failures.exists {
            case e: IllegalStateException => e.getMessage == "decode"
            case _ => false
          }),
          releases.count == 1,
          releases.allFreed,
          cap.getExceptionMode
        )
      }
    },
    test("callback cancellation and early take release the clone and restore the source") {
      val releases = new CountingMatReleases
      ZIO.scoped {
        for
          _ <- loadNatives
          cap <- capture(failAt = None)
          entered <- Promise.make[Nothing, Unit]
          fiber <- processFrames(cap)(_ => entered.succeed(()) *> ZIO.never)(using releases).runDrain.fork
          _ <- entered.await
          exit <- fiber.interrupt
          cap2 <- capture(failAt = None)
          values <- processFrames(cap2)(m => ZIO.attemptBlocking(m.rows()))(using releases).take(1).runCollect
        yield assertTrue(
          exit.isInterrupted,
          values.toList == List(8),
          releases.count == 2,
          releases.allFreed,
          releases.allBlocking,
          cap.getExceptionMode,
          cap2.getExceptionMode,
          cap.restoredOn.get.contains("blocking"),
          cap2.restoredOn.get.contains("blocking")
        )
      }
    },
    test("interruption after clone allocation but before callback adoption releases that clone") {
      val releases = new CountingMatReleases
      val allocated = new CountDownLatch(1)
      val deliver = new CountDownLatch(1)
      val entered = new AtomicInteger()
      val acquiring = new AtomicReference[Fiber[Any, Any]]()
      ZIO
        .scoped {
          for
            _ <- loadNatives
            cap <- capture(failAt = None)
            fiber <- processFramesWith(cap, 1) { view =>
              // ZStream runs this acquisition in an internal channel fiber. Interrupting only the
              // runDrain wrapper races propagation to that fiber against opening the handoff gate.
              acquiring.set(Unsafe.unsafe { implicit unsafe =>
                Fiber.currentFiber().getOrElse(throw IllegalStateException("no acquisition fiber"))
              })
              val owner = Managed(view.clone())(using releases)
              allocated.countDown()
              // Bounded only to keep a broken test from hanging the suite.
              if !deliver.await(10, TimeUnit.SECONDS) then
                owner.release()
                throw IllegalStateException("handoff test timed out")
              owner
            }(m => ZIO.succeed(entered.incrementAndGet()) *> ZIO.attemptBlocking(m.rows())).runDrain.fork
            ready <- ZIO.attemptBlocking(allocated.await(10, TimeUnit.SECONDS))
            target <- ZIO
              .fromOption(Option(acquiring.get()))
              .orDieWith(_ => IllegalStateException("clone acquisition did not start"))
            // Queue interruption on the acquiring fiber itself before letting it return the clone.
            _ <- target.interruptFork
            pending <- fiber.poll
            _ <- ZIO.succeed(deliver.countDown())
            exit <- fiber.await
          yield assertTrue(
            ready,
            pending.isEmpty,
            exit.isInterrupted,
            entered.get == 0,
            releases.count == 1,
            releases.allFreed,
            releases.allBlocking,
            cap.getExceptionMode
          )
        }
        .provideLayer(Runtime.enableCurrentFiber)
    },
    test("buffer cancellation discards only reduced results, never allocated clones") {
      val releases = new CountingMatReleases
      val acquired = new ConcurrentLinkedQueue[Mat]()
      ZIO.scoped {
        for
          _ <- loadNatives
          cap <- capture(failAt = None)
          result <- processFramesWith(cap, 1) { view =>
            val raw = view.clone()
            acquired.add(raw)
            Managed(raw)(using releases)
          }(m => ZIO.yieldNow *> ZIO.attemptBlocking(m.rows())).buffer(2).take(1).runCollect
        yield assertTrue(
          result.toList == List(8),
          acquired.size() >= 1,
          acquired.size() == releases.count,
          acquired.asScala.forall(_.empty()),
          releases.allBlocking
        )
      }
    },
    test("cleanup waits uninterruptibly and a cleanup defect survives cancellation") {
      val started = new CountDownLatch(1)
      val finish = new CountDownLatch(1)
      val cleanup = RuntimeException("interrupted cleanup")
      val releases = new AtomicInteger()
      val r = new Releasable[String]:
        def release(value: String): Unit =
          releases.incrementAndGet()
          started.countDown()
          if !finish.await(10, TimeUnit.SECONDS) then throw IllegalStateException("cleanup test timed out")
          throw cleanup
      for
        entered <- Promise.make[Nothing, Unit]
        fiber <- useManaged(ZIO.succeed(Managed("value")(using r)))(_ =>
          entered.succeed(()) *> ZIO.never
        ).fork
        _ <- entered.await
        _ <- fiber.interruptFork
        ready <- ZIO.attemptBlocking(started.await(10, TimeUnit.SECONDS))
        pending <- fiber.poll
        _ <- fiber.interruptFork
        _ <- ZIO.succeed(finish.countDown())
        exit <- fiber.await
      yield assertTrue(
        ready,
        pending.isEmpty,
        releases.get == 1,
        exit.isInterrupted,
        exit.causeOption.exists(_.defects.contains(cleanup))
      )
    },
    test("generic acquisition and Mat adoption finalize on the blocking executor after yielding") {
      val releases = new CountingMatReleases
      for
        _ <- loadNatives
        _ <- ZIO.scoped(acquireRelease(Mat(8, 8, CvType.CV_8UC1))(using releases) *> ZIO.yieldNow)
        raw <- ZIO.attemptBlocking(Mat(8, 8, CvType.CV_8UC1))
        _ <- ZIO.scoped(raw.scoped(using releases) *> ZIO.yieldNow)
      yield assertTrue(releases.count == 2, releases.allFreed, releases.allBlocking)
    }
  )
