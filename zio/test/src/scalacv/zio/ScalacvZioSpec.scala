package scalacv.zio

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{FileSystems, Files, Path}

import _root_.zio.*
import _root_.zio.test.*
import _root_.zio.test.Assertion.*
import org.opencv.core.{CvType, Mat, Point as CvPoint, Scalar as CvScalar, Size as CvSize}
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.CascadeClassifier
import org.opencv.videoio.{VideoCapture, VideoWriter}

import scalacv.*

/** The ZIO module's integration specs. Every native object here is acquired into a scope, so the specs also
  * serve as evidence that scope release actually fires — a leak would not fail an assertion, but the
  * finalizer-disarm and release paths are exercised under ZIO's acquisition semantics.
  */
object ScalacvZioSpec extends ZIOSpecDefault:
  import ZioFixtures.*

  private val FrameCount = 8
  // Grey level of frame i is GreyBase + i * GreyStep; MJPG is lossy, so a decoded level is only within
  // GreyTolerance of it — far below the step, so neighbouring frames cannot be mistaken for each other.
  private val GreyBase = 10
  private val GreyStep = 20
  private val GreyTolerance = 8.0
  private val MissingVideo = "/does/not/exist.avi"
  private val MissingImage = "/does/not/exist.png"
  // Far past any device a test machine has, so the open must fail.
  private val MissingCameraIndex = 9999
  // A native call, so it must not run until loadNatives has: lazy, not val.
  private lazy val fourcc = VideoWriter.fourcc('M', 'J', 'P', 'G')

  /** Writes a short MJPG/AVI whose frames are individually identifiable by their grey level, which steps by
    * [[GreyStep]] per frame (a white marker whose x-position tracks the frame index is drawn too, but the
    * tests read only the grey). [[assertFrameGreys]] checks that level per index, so a dropped, repeated or
    * reordered frame fails it. MJPG is the one writer always built in to bytedeco's OpenCV.
    */
  private def writeSample(): ZIO[Scope, Throwable, Path] =
    tempFile("scalacv-zio-", ".avi").flatMap(path => ZIO.attemptBlocking(writeFrames(path)))

  private def writeFrames(path: Path): Path =
    val writer = VideoWriter(path.toString, fourcc, 10.0, CvSize(64, 64), true)
    Cleanup.releasingAfter(writer.release()):
      require(writer.isOpened, "could not open an MJPG VideoWriter")
      (0 until FrameCount).foreach: i =>
        val grey = expectedGrey(i)
        val f = Mat(64, 64, CvType.CV_8UC3, CvScalar(grey, grey, grey))
        Cleanup.releasingAfter(f.release()):
          Imgproc.rectangle(f, CvPoint(4 + i * 6, 28), CvPoint(12 + i * 6, 36), CvScalar(255, 255, 255), -1)
          writer.write(f)
      path

  private def expectedGrey(frameIndex: Int): Double = (GreyBase + frameIndex * GreyStep).toDouble

  /** Exactly [[FrameCount]] grey levels, each within [[GreyTolerance]] of the level written at its index. */
  private def assertFrameGreys(greys: Chunk[Double]): TestResult =
    assertTrue(greys.size == FrameCount) &&
      assertTrue(greys.zipWithIndex.forall((grey, i) => math.abs(grey - expectedGrey(i)) < GreyTolerance))

  private def openCapture(path: String): ZIO[Scope, Throwable, VideoCapture] =
    acquireRelease(VideoCapture(path)).flatMap: cap =>
      ZIO.fromEither(Either.cond(cap.isOpened, cap, RuntimeException(s"cannot open $path")))

  /** The typed failure of opening a missing `source`: OpenCV's own "could not open" for that source, which
    * `Video.open` reports as a `CvError.NativeCall` naming it.
    */
  private def openFailedFor(source: String): Assertion[CvError] =
    isSubtype[CvError.NativeCall](hasField("operation", _.operation, containsString(source)))

  /** A `CvError.DecodeFailed` for exactly `path`. */
  private def decodeFailedFor(path: String): Assertion[CvError] =
    isSubtype[CvError.DecodeFailed](hasField("path", _.path, equalTo(path)))

  /** The module source. The build passes its path as `-Dscalacv.zio.source` (see `zio.test.forkArgs`);
    * without the property, or if it points nowhere, the file is located by walking up from the test's working
    * directory — Mill forks tests from either the build root or the module directory, both ancestors of (or
    * equal to) the tree that holds this file. `None` only if neither resolves, and then the scan test fails
    * rather than passing over a source it never read.
    */
  private def moduleSource: Option[String] =
    val rel = Path.of("zio", "src", "scalacv", "zio", "package.scala")
    val fromProperty = sys.props.get("scalacv.zio.source").map(Path.of(_))
    val fromWalk = Iterator
      .iterate(Option(Path.of("").toAbsolutePath))(_.flatMap(p => Option(p.getParent)))
      .takeWhile(_.isDefined)
      .flatten
      .map(_.resolve(rel))
    (fromProperty.iterator ++ fromWalk)
      .find(Files.exists(_))
      .map(Files.readString(_, UTF_8))

  private val BlockComment = """(?s)/\*.*?\*/""".r
  private val LineComment = """//[^\n]*""".r
  private val ComputeExecutorAttempt = """\bZIO\.attempt\b(?!Blocking)""".r

  /** `source` without its block and line comments, so a Scaladoc example cannot trip a code scan. */
  private def withoutComments(source: String): String =
    LineComment.replaceAllIn(BlockComment.replaceAllIn(source, ""), "")

  /** Whether `code` calls the compute-executor `ZIO.attempt` in any call form: parens, braces or colon. */
  private def usesComputeExecutorAttempt(code: String): Boolean =
    ComputeExecutorAttempt.findFirstIn(code).isDefined

  override def spec: Spec[TestEnvironment & Scope, Any] = suite("scalacv-zio")(
    test("Mat.scoped frees a Mat when the scope closes"):
      for
        _ <- loadNatives
        // Capture the raw Mat so we can inspect it after the scope has closed.
        raw <- ZIO.succeed(Mat(32, 32, CvType.CV_8UC3))
        inside <- ZIO.scoped(raw.scoped.map(_.dataAddr()))
      yield assertTrue(inside != 0L) && assertTrue(raw.dataAddr() == 0L) // live in scope, freed by it
    ,

    test("acquireRelease frees a handle type through the delete bridge"):
      given Releasable[CascadeClassifier] =
        Releasable.nativeHandle
      for
        _ <- loadNatives
        c <- ZIO.succeed(CascadeClassifier())
        _ <- ZIO.scoped(acquireRelease(c))
      yield assertTrue(c.getNativeObjAddr == 0L) // nativeObj zeroed => finalizer is disarmed
    ,

    test("Mat.scoped still releases when the scoped effect fails"):
      for
        _ <- loadNatives
        raw <- ZIO.succeed(Mat(16, 16, CvType.CV_8UC1))
        boom = RuntimeException("boom")
        exit <- ZIO.scoped(raw.scoped *> ZIO.fail(boom)).exit
      yield assert(exit)(fails(equalTo(boom))) && assertTrue(raw.dataAddr() == 0L)
    ,

    test("frameStream reads every written frame, in order"):
      ZIO.scoped:
        for
          _ <- loadNatives
          path <- writeSample()
          cap <- openCapture(path.toString)
          // Reduce each borrowed frame to a scalar signal INSIDE the stream, per the borrowing
          // contract. Collecting the Mats themselves would collect N aliases of one buffer.
          greys <- frameStream(cap)
            // The fill is grey, so any channel at a non-marker pixel carries the per-frame level.
            .map(f => f.get(2, 2)(0): Double)
            .runCollect
        yield assertFrameGreys(greys)
    ,

    test("frameStream stays flat in memory: every element is a view over the same one buffer"):
      ZIO.scoped:
        for
          _ <- loadNatives
          path <- writeSample()
          cap <- openCapture(path.toString)
          addrs <- frameStream(cap).map(_.dataAddr()).runCollect
        yield
          // Non-memoizing: one decode buffer reused across all frames. If this ever reports N
          // distinct addresses, the stream has started retaining frames and the contract is broken.
          assertTrue(addrs.size == FrameCount) &&
            assertTrue(addrs.toSet.size == 1)
    ,

    test("frameStream spends each frame when the stream advances, and the last one when the stream ends"):
      ZIO.scoped:
        for
          _ <- loadNatives
          path <- writeSample()
          cap <- openCapture(path.toString)
          previous <- Ref.make(Option.empty[BorrowedMat])
          violations <- Ref.make(0)
          pulled <- frameStream(cap).mapZIO { view =>
            previous.get.flatMap:
              case Some(spent) =>
                // One pull later the previous view must refuse every access — loudly, instead of
                // serving stale pixels from the buffer the stream has already decoded over.
                ZIO
                  .attempt(spent.dataAddr())
                  .either
                  .flatMap:
                    case Left(_: IllegalStateException) => ZIO.unit
                    case _ => violations.update(_ + 1)
              case None => ZIO.unit
            *> previous.set(Some(view))
          }.runCount
          last <- previous.get
          afterEnd <- ZIO.foreach(last)(view => ZIO.attempt(view.dataAddr()).either)
          n <- violations.get
        yield assertTrue(pulled == FrameCount.toLong) &&
          assertTrue(n == 0) &&
          // The stream is over and its scope has closed: the final frame's view is spent too.
          assertTrue(afterEnd.exists(_.swap.exists(_.isInstanceOf[IllegalStateException])))
    ,

    test(
      "frameStream with a larger retry bound streams a healthy file unchanged and rejects a bound below one"
    ):
      ZIO.scoped:
        for
          _ <- loadNatives
          path <- writeSample()
          cap <- openCapture(path.toString)
          // attemptsPerFrame rides out dropped frames on live sources; on a file every read succeeds
          // on the first try, so a larger bound must stream exactly the same frames.
          withRetry <- frameStream(cap, attemptsPerFrame = 3).runCount
          // Below one is a programmer error, surfaced in the error channel rather than as a defect.
          invalid <- frameStream(cap, 0).runCount.exit
        yield assertTrue(withRetry == FrameCount.toLong) &&
          assertTrue(
            invalid.causeOption.exists(
              _.failures.exists(_.isInstanceOf[IllegalArgumentException])
            )
          )
    ,

    test("frameStream forces exception mode off, completes at EOF, and restores the caller's mode"):
      ZIO.scoped:
        for
          _ <- loadNatives
          path <- writeSample()
          cap <- openCapture(path.toString)
          // Exception mode ON: OpenCV reports plain end-of-file through the same CvException it uses for a
          // broken stream, so without the stream's save/off/restore guard EOF would fail the stream rather
          // than end it. With the guard, the stream completes normally over every written frame.
          _ <- ZIO.succeed(cap.setExceptionMode(true))
          exit <- frameStream(cap).runCount.exit
          restored <- ZIO.succeed(cap.getExceptionMode)
        yield assertTrue(exit == Exit.succeed(FrameCount.toLong)) &&
          // The mode we set before streaming is put back when the stream ends.
          assertTrue(restored)
    ,

    test(
      "captureScoped on a nonexistent video fails with a typed CvError naming the path, not an empty stream"
    ):
      for
        _ <- loadNatives
        exit <- ZIO.scoped(captureScoped(MissingVideo)).exit
      yield assert(exit)(fails(openFailedFor(MissingVideo)))
    ,

    test("captureScoped on a camera index with no device fails with a typed CvError, not a defect"):
      for
        _ <- loadNatives
        exit <- ZIO.scoped(captureScoped(MissingCameraIndex)).exit
        options = CaptureOptions.withTimeout(5.seconds.asFiniteDuration)
        withOptions <- ZIO.scoped(captureScoped(MissingCameraIndex, options)).exit
      yield assert(exit)(fails(isSubtype[CvError](anything))) &&
        assert(withOptions)(fails(isSubtype[CvError](anything))) &&
        assertTrue(withOptions.causeOption.exists(_.defects.isEmpty))
    ,

    test("frameStream on a capture that never opened fails rather than completing with zero frames"):
      ZIO.scoped:
        for
          _ <- loadNatives
          // The VideoCapture constructor cannot report failure: OpenCV signals "could not open that" by
          // leaving isOpened false, so this is a live object whose every read() returns false. Without the
          // guard the stream would end on its first pull and a typo'd path would be reported as a video
          // with no frames in it.
          cap <- acquireRelease(VideoCapture(MissingVideo))
          isOpen <- ZIO.succeed(cap.isOpened)
          exit <- frameStream(cap).runCount.exit
          copiedExit <- framesCopied(cap).runCount.exit
        yield assertTrue(!isOpen) &&
          // Typed, not a bare Throwable: the caller can tell "this source never opened" from a decode error.
          assert(exit)(fails(isSubtype[CvError.LoadFailed](anything))) &&
          // framesCopied delegates to frameStream, so it must inherit the check rather than the defect.
          assert(copiedExit)(fails(isSubtype[CvError.LoadFailed](anything)))
    ,

    test("captureScoped streams a real source and closes it with the scope"):
      ZIO.scoped:
        for
          _ <- loadNatives
          path <- writeSample()
          count <- ZIO.scoped(captureScoped(path.toString).flatMap(c => frameStream(c).runCount))
          // Let the capture escape its scope so the assertion can see the state the scope left it in.
          cap <- ZIO.scoped(captureScoped(path.toString))
        yield assertTrue(count == FrameCount.toLong) &&
          // VideoCapture.release() closes the source, so a released capture reports itself as not open.
          assertTrue(!cap.isOpened)
    ,

    test("imageScoped reads and closes an image; a missing path fails as a typed CvError"):
      ZIO.scoped:
        for
          _ <- loadNatives
          path <- blankPng("scalacv-zio-img-")
          // Success: the image is read, usable inside the scope, and closed when it ends.
          dims <- ZIO.scoped(imageScoped(path).map(img => (img.width, img.height)))
          // Failure travels in the typed CvError channel, not as an unchecked defect.
          failed <- ZIO.scoped(imageScoped(MissingImage)).exit
        yield assertTrue(dims == (8, 8)) &&
          assert(failed)(fails(decodeFailedFor(MissingImage))) &&
          assertTrue(failed.causeOption.exists(_.defects.isEmpty))
    ,

    test("no native or filesystem call is wrapped in the compute-executor ZIO.attempt"):
      // Every blocking native/filesystem site was moved onto the blocking pool (attemptBlocking,
      // attemptBlockingInterrupt, ZIO.blocking). A plain `ZIO.attempt(` in the module would park such a
      // call on the CPU-sized default executor. Comments are stripped first so only real code is scanned:
      // a Scaladoc example may still mention ZIO.attempt without tripping this check.
      moduleSource match
        case Some(src) => assertTrue(!usesComputeExecutorAttempt(withoutComments(src)))
        case None =>
          val cwd = Path.of("").toAbsolutePath
          assertNever(s"zio/src/scalacv/zio/package.scala not found from $cwd")
    ,

    test("the compute-executor scan flags every ZIO.attempt call form and ignores the blocking variants"):
      assertTrue(
        usesComputeExecutorAttempt("ZIO.attempt(x)"),
        usesComputeExecutorAttempt("ZIO.attempt { x }"),
        usesComputeExecutorAttempt("ZIO.attempt:"),
        !usesComputeExecutorAttempt("ZIO.attemptBlocking(x)"),
        !usesComputeExecutorAttempt("ZIO.attemptBlockingInterrupt(x)"),
        withoutComments("a /* ZIO.attempt(x) */ b // ZIO.attempt(y)\nc") == "a  b \nc"
      )
    ,

    test("Mat.scoped frees the Mat when the fiber holding the scope is interrupted"):
      for
        _ <- loadNatives
        raw <- ZIO.succeed(Mat(16, 16, CvType.CV_8UC1))
        // Interrupt only once the scope has acquired the Mat: an interrupt landing before acquisition
        // would leave the Mat live and make the assertion flaky. fiber.interrupt awaits the fiber's
        // finalizers, so the address check after it is deterministic.
        acquired <- Promise.make[Nothing, Unit]
        fiber <- ZIO.scoped(raw.scoped *> acquired.succeed(()) *> ZIO.never).fork
        _ <- acquired.await
        _ <- fiber.interrupt
        freedOnInterrupt <- ZIO.succeed(raw.dataAddr() == 0L)
      yield assertTrue(freedOnInterrupt)
    ,

    test("a throwing acquireRelease acquisition fails in the error channel"):
      for
        _ <- loadNatives
        exit <- ZIO.scoped(acquireRelease[Mat](throw RuntimeException("no"))).exit
      // A constructor that throws is a failure the caller can handle, not a defect that kills the fiber.
      yield assert(exit)(fails(hasMessage(equalTo("no"))))
    ,

    test("fromCv keeps the CvError typed and is lazy, so a throwing thunk dies"):
      val e = CvError.DecodeFailed("p", "d")
      // Building the effect must not run the thunk: if fromCv were eager this line would throw at
      // construction, outside any error channel.
      val deferred = fromCv[Int](throw RuntimeException("boom"))
      for
        ok <- fromCv(Right(7))
        typed <- fromCv[Int](Left(e)).exit
        thrown <- deferred.exit
      yield assertTrue(ok == 7) &&
        assert(typed)(fails(equalTo(e))) &&
        // A thunk that throws is a defect of the run, never a typed CvError.
        assert(thrown)(dies(anything))
    ,

    test("readImage returns a live caller-owned image and DecodeFailed for a missing path"):
      ZIO.scoped:
        for
          _ <- loadNatives
          path <- blankPng("scalacv-zio-read-")
          img <- readImage(path.toString)
          _ <- ZIO.addFinalizer(nativeFinalizer(img.close()))
          dims <- ZIO.succeed((img.width, img.height))
          // Caller-owned: readImage never closes it (the finalizer above is only a safety net for a failed
          // assertion), and closing it twice is the documented no-op.
          _ <- ZIO.succeed { img.close(); img.close() }
          missing <- readImage(MissingImage).exit
        yield assertTrue(dims == (8, 8)) &&
          assert(missing)(fails(decodeFailedFor(MissingImage)))
    ,

    test("loadNatives is idempotent"):
      (loadNatives *> loadNatives).exit.map(exit => assert(exit)(succeeds(anything)))
    ,

    test(
      "framesCopied yields one distinct owned buffer per frame whose pixels survive later pulls and are " +
        "freed by release"
    ):
      ZIO.scoped:
        for
          _ <- loadNatives
          path <- writeSample()
          cap <- openCapture(path.toString)
          frames <- ZIO.acquireRelease(framesCopied(cap).runCollect)(fs =>
            nativeFinalizer(fs.foreach(_.release()))
          )
          raws = frames.map(_.get)
          // Read only after the whole stream has completed: aliases of the one decode buffer would all
          // show the last frame's grey here, whereas true clones keep the level they were pulled with.
          greys = raws.map(_.get(2, 2)(0): Double)
          addrs = raws.map(_.dataAddr())
          _ <- ZIO.succeed(frames.foreach(_.release()))
          freed = raws.forall(_.dataAddr() == 0L)
        yield assertTrue(addrs.size == FrameCount) &&
          assertTrue(addrs.toSet.size == FrameCount) &&
          assertFrameGreys(greys) &&
          assertTrue(freed)
    ,

    test(
      "frameStream restores exception mode after take(n) and after a failing consumer, and leaves the " +
        "capture open with exactly the unconsumed frames"
    ):
      ZIO.scoped:
        for
          _ <- loadNatives
          path <- writeSample()
          cap <- openCapture(path.toString)
          _ <- ZIO.succeed(cap.setExceptionMode(true))
          // Early exit by the consumer, not by EOF: the stream's finalizer must still run.
          taken <- frameStream(cap).take(2).runCount
          afterTake <- ZIO.succeed(cap.getExceptionMode)
          consumer = RuntimeException("consumer")
          failed <- frameStream(cap).mapZIO(_ => ZIO.fail(consumer)).runDrain.exit
          afterFailure <- ZIO.succeed(cap.getExceptionMode)
          // The stream is pull-based, so the two early exits consumed exactly two frames plus the one the
          // failing consumer was handed; a finalizer that released the capture would yield zero here.
          remaining <- frameStream(cap).runCount
        yield assertTrue(taken == 2L) &&
          assertTrue(afterTake) &&
          assert(failed)(fails(equalTo(consumer))) &&
          assertTrue(afterFailure) &&
          assertTrue(remaining == FrameCount - 3L)
    ,

    test("acquireRelease frees the Mat when the fiber holding the scope is interrupted"):
      for
        _ <- loadNatives
        raw <- ZIO.succeed(Mat(16, 16, CvType.CV_8UC1))
        acquired <- Promise.make[Nothing, Unit]
        fiber <- ZIO.scoped(acquireRelease(raw) *> acquired.succeed(()) *> ZIO.never).fork
        _ <- acquired.await
        _ <- fiber.interrupt
      yield assertTrue(raw.dataAddr() == 0L)
    ,

    test("the Path readImage and imageScoped decode colour by default and one channel with Grayscale"):
      ZIO.scoped:
        for
          _ <- loadNatives
          path <- blankPng("scalacv-zio-grey-")
          grey <- readImage(path, ImreadFlags.Grayscale)
          _ <- ZIO.addFinalizer(nativeFinalizer(grey.close()))
          colour <- readImage(path)
          _ <- ZIO.addFinalizer(nativeFinalizer(colour.close()))
          // Read now: assertTrue evaluates its operands lazily, after this scope has closed both images.
          channels = (grey.channels, colour.channels)
          scoped <- ZIO.scoped(imageScoped(path, ImreadFlags.Grayscale).map(_.channels))
          scopedColour <- ZIO.scoped(imageScoped(path).map(_.channels))
        yield assertTrue(channels == (1, 3), scoped == 1, scopedColour == 3)
    ,

    test("captureScoped with explicit options streams every written frame"):
      ZIO.scoped:
        for
          _ <- loadNatives
          path <- writeSample()
          options = CaptureOptions.withTimeout(5.seconds.asFiniteDuration)
          count <- ZIO.scoped(captureScoped(path.toString, options).flatMap(c => frameStream(c).runCount))
        yield assertTrue(count == FrameCount.toLong)
    ,

    test("the Path captureScoped streams a real video, closes with the scope, and fails typed when missing"):
      ZIO.scoped:
        for
          _ <- loadNatives
          path <- writeSample()
          options = CaptureOptions.withTimeout(5.seconds.asFiniteDuration)
          count <- ZIO.scoped(captureScoped(path).flatMap(c => frameStream(c).runCount))
          withOptions <- ZIO.scoped(captureScoped(path, options).flatMap(c => frameStream(c).runCount))
          cap <- ZIO.scoped(captureScoped(path))
          failed <- ZIO.scoped(captureScoped(Path.of(MissingVideo))).exit
        yield assertTrue(
          count == FrameCount.toLong,
          withOptions == FrameCount.toLong,
          !cap.isOpened,
          failed.causeOption.exists(_.defects.isEmpty)
        ) && assert(failed)(fails(openFailedFor(MissingVideo)))
    ,

    test("the Path captureScoped rejects a non-default filesystem Path without touching the host file"):
      ZIO.scoped:
        for
          _ <- loadNatives
          hostVideo <- writeSample()
          dir <- ZIO.acquireRelease(ZIO.attemptBlocking(Files.createTempDirectory("scalacv-zio-zip-")))(d =>
            nativeFinalizer:
              Files.deleteIfExists(d.resolve("archive.zip"))
              Files.deleteIfExists(d)
          )
          zipFs <- ZIO.acquireRelease(
            ZIO.attemptBlocking(
              FileSystems.newFileSystem(dir.resolve("archive.zip"), java.util.Map.of("create", "true"))
            )
          )(fs => nativeFinalizer(fs.close()))
          shadowed = zipFs.getPath(hostVideo.toString)
          defaultExit <- ZIO.scoped(captureScoped(shadowed)).exit
          optionsExit <- ZIO.scoped(captureScoped(shadowed, CaptureOptions.Default)).exit
          expectedFailure = isSubtype[CvError.LoadFailed](
            hasField("resource", (e: CvError.LoadFailed) => e.resource, equalTo(shadowed.toString)) &&
              hasField("details", (e: CvError.LoadFailed) => e.details, containsString("jar"))
          )
        yield assert(defaultExit)(fails(expectedFailure)) &&
          assert(optionsExit)(fails(expectedFailure)) &&
          assertTrue(
            defaultExit.causeOption.exists(_.defects.isEmpty),
            optionsExit.causeOption.exists(_.defects.isEmpty)
          )
    ,

    test("processFrames on a capture that never opened fails with LoadFailed and clones nothing"):
      val releases = new ZioFixtures.CountingMatReleases
      given Releasable[Mat] = releases
      ZIO.scoped:
        for
          _ <- loadNatives
          cap <- acquireRelease(VideoCapture(MissingVideo))
          exit <- processFrames(cap)(frame => ZIO.succeed(frame.rows())).runCount.exit
        yield assert(exit)(fails(isSubtype[CvError.LoadFailed](anything))) && assertTrue(
          releases.count == 0
        )
    ,

    test("useZIO on a released Managed dies with IllegalStateException and does not release again"):
      val releases = new ZioFixtures.CountingMatReleases
      for
        _ <- loadNatives
        owner <- ZIO.attemptBlocking(Managed(Mat(8, 8, CvType.CV_8UC1))(using releases))
        _ <- ZIO.attemptBlocking(owner.release())
        exit <- owner.useZIO(m => ZIO.succeed(m.rows())).exit
      yield assertTrue(
        exit.causeOption.exists(_.defects.exists(_.isInstanceOf[IllegalStateException])),
        releases.count == 1
      )
  )
