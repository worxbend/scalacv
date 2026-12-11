package scalacv

import java.nio.file.Path

import scala.util.Using

import _root_.zio.{Runtime, Unsafe, ZIO}
import org.opencv.core.{CvType, Mat}

import scalacv.TestEither.orFail
import scalacv.graphs.{Animation, Picture}
import scalacv.vision.*

/** Native-leak regression gate. Each test drives a workload a few hundred times and asserts process RSS stays
  * bounded — the signal that sees `org.opencv.core.Mat` buffers (see [[LeakAssertions]]). This suite owns its
  * JVM (the `leaks` module), so RSS is not contaminated by other suites.
  *
  * These complement the deterministic contract tests in `core.test` (which assert a consumed handle throws on
  * reuse): those prove *a* handle was released; these prove memory does not accumulate at scale.
  *
  * Every workload names, in its comment, the smallest Mat a regression on its path would leak per iteration
  * and shows `bytes × iterations` in MiB against the 48 MiB tolerance; [[LeakAssertions.assertBounded]]
  * refuses a configuration whose full leak would not clear three times that tolerance. Fixtures are generated
  * — a 30-frame 320×240 MJPEG `.avi` and a 640×480 PNG, written once per suite into a temp dir.
  */
class LeakTest extends SuiteTempDirectories:

  /** Runs `effect` to completion on the default runtime, rethrowing a failure as the test's own error. */
  private def runZio[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe(implicit unsafe => Runtime.default.unsafe.run(effect).getOrThrowFiberFailure())

  private val FrameCount = 30

  // The two fixture sizes: the recorded clip's frames and every full-size image or canvas a workload builds.
  private val ClipWidth = 320
  private val ClipHeight = 240
  private val FullWidth = 640
  private val FullHeight = 480

  /** Bytes in one Mat of `width` x `height` with `bytesPerPixel` bytes per pixel. */
  private def matBytes(width: Int, height: Int, bytesPerPixel: Int): Long =
    width.toLong * height * bytesPerPixel

  private val ClipFrameBytes = matBytes(ClipWidth, ClipHeight, bytesPerPixel = 3)
  private val FullFrameBytes = matBytes(FullWidth, FullHeight, bytesPerPixel = 3)
  private val FullGrayBytes = matBytes(FullWidth, FullHeight, bytesPerPixel = 1)
  private val FullShortMapBytes = matBytes(FullWidth, FullHeight, bytesPerPixel = 2)
  // Under the suite root, so SuiteTempDirectories.afterAll deletes it even when beforeAll failed part way.
  private lazy val fixtures: Path = suiteTempDirectory("scalacv-leaks-")
  private def avi: String = fixtures.resolve("frames.avi").toString
  private def png: String = fixtures.resolve("white.png").toString
  private def reEncoded: String = fixtures.resolve("re-encoded.avi").toString
  private def gifOut: String = fixtures.resolve("error-path.gif").toString
  private def recorded: String = fixtures.resolve("animation.avi").toString

  /** A frame source whose fourth frame fails, after three canvases have been rendered. */
  private def throwingAtFrame3(i: Int): Picture =
    if i == 3 then throw IllegalStateException("frame 3") else Picture.dot(Point(10, 10))

  override def beforeAll(): Unit =
    OpenCv.load()
    Recorder
      .using(avi, Size(ClipWidth, ClipHeight)): recorder =>
        // Varying colours so the MJPEG frames are real encodes, not thirty copies of one macroblock.
        for i <- 0 until FrameCount do
          Using.resource(Image.blank(ClipWidth, ClipHeight, Scalar(i * 8, 255 - i * 8, 128))): frame =>
            recorder.write(frame).orFail
      .orFail
    Image.blank(FullWidth, FullHeight, Scalar.White).write(png).orFail

  test("the high-level Image pipeline holds one Mat and does not accumulate"):
    // The smallest Mat in the chain is a single-channel 640×480 intermediate (gray/blur/canny): 307,200 B.
    // Leaking one per iteration is 307,200 × 500 = 153.6 MB = 146.5 MiB, past the 48 MiB tolerance and past
    // the 3× floor; the 640×480×3 input (921,600 B) would be 439.5 MiB.
    LeakAssertions.assertBounded("Image pipeline", n = 500, leakBytesPerIteration = FullGrayBytes): () =>
      Image
        .blank(FullWidth, FullHeight, Scalar.White)
        .gray
        .blur(2)
        .canny(80, 160)
        .bytes(".png")
        .orFail

  test("blurBackground on the error path frees the receiver — no leak per failed call"):
    // A size-mismatched mask makes every call throw; the fix frees the receiver on that path. A regression
    // would leak the 640×480×3 receiver (921,600 B) per call: 921,600 × 200 = 184.3 MB = 175.8 MiB, well past
    // the 48 MiB tolerance. (The original 320×240 receiver over 200 calls was 43.9 MiB — under tolerance, so
    // the gate passed while leaking.)
    LeakAssertions.assertBounded(
      "blurBackground error path",
      n = 200,
      leakBytesPerIteration = FullFrameBytes
    ): () =>
      Using.resource(Image.blank(2, 2, Scalar.Black, channels = 1)): badMask =>
        // Deliberately unowned here: closing it would hide the very leak this gate measures. Expected to
        // throw; the fix already freed img on that path.
        val img = Image.blank(FullWidth, FullHeight, Scalar(0, 0, 255))
        intercept[IllegalArgumentException](img.blurBackground(badMask).close())

  test("undistort with a fresh Intrinsics per call does not leak the frame"):
    // What RSS can see here is the 640×480×3 frame (921,600 B): 921,600 × 300 = 276.5 MB = 263.7 MiB. The
    // 3×3 camera matrix and 4×1 distortion vector Intrinsics allocates per call are ~100 B each — below RSS
    // resolution at any sane n — so their release is proven by the deterministic suites in core.test, not
    // here.
    val intr = Intrinsics(fx = 500, fy = 500, cx = 320, cy = 240, distortion = Seq(0.1, -0.05, 0, 0))
    LeakAssertions.assertBounded("undistort", n = 300, leakBytesPerIteration = FullFrameBytes): () =>
      Image.blank(FullWidth, FullHeight, Scalar.White).undistort(intr).close()

  test("prepared undistortion releases cached maps and per-frame results"):
    val intr = Intrinsics(500, 500, 320, 240, Seq(0.1, -0.05, 0, 0))
    Managed.use(Mat(FullHeight, FullWidth, CvType.CV_8UC3, Scalar.White.toCv)): source =>
      // Each preparation holds two 640×480 maps: CV_16SC2 (4 B/px = 1,228,800 B) and CV_16UC1 (2 B/px =
      // 614,400 B); each remap result is 640×480×3 = 921,600 B. The smallest single leak is the CV_16UC1 map:
      // 614,400 × 250 = 153.6 MB = 146.5 MiB, past the 48 MiB tolerance.
      LeakAssertions.assertBounded("prepared undistort", n = 250, leakBytesPerIteration = FullShortMapBytes):
        () =>
          Using.resource(Undistorter.prepare(intr, Size(FullWidth, FullHeight))): prepared =>
            prepared(source).release()
            prepared(source).release()

  test("the zio Scope mapping releases like any other owner — no accumulation over repeated scopes"):
    // scalacv.zio.acquireRelease routes release through the same Releasable as Managed; a regression in the
    // Scope mapping would leak a 640×480×3 Mat (921,600 B) per scope: 921,600 × 200 = 184.3 MB = 175.8 MiB.
    import scalacv.zio.acquireRelease
    LeakAssertions.assertBounded("zio scoped Mats", n = 200, leakBytesPerIteration = FullFrameBytes): () =>
      runZio(ZIO.scoped(acquireRelease(Mat(FullHeight, FullWidth, CvType.CV_8UC3)))): Unit

  test("Video.frames borrows one buffer across a whole file"):
    // The frame source decodes every frame into one reused buffer. If it instead retained a 320×240×3 frame
    // (230,400 B) per `next`, one pass over the file leaks 30 × 230,400 = 6,912,000 B, and 100 passes leak
    // 691.2 MB = 659.2 MiB.
    LeakAssertions.assertBounded(
      "Video.frames",
      n = 100,
      leakBytesPerIteration = FrameCount * ClipFrameBytes
    ): () =>
      Video
        .open(avi)
        .orFail
        .use: capture =>
          val decoded = Video.frames(capture)(_.count(frame => frame.rows == ClipHeight))
          assertEquals(decoded, FrameCount)

  test("Image.reading with sequential copies and transforms releases through the scope registry"):
    // Every `copy` registers a 640×480×3 clone (921,600 B) with the reading scope's registry and `gray`
    // replaces it with its successor. If the registry lost track of either, ten copies per scope leak
    // 10 × 921,600 = 9,216,000 B, and 60 scopes leak 553.0 MB = 527.3 MiB.
    LeakAssertions.assertBounded("Image.reading copies", n = 60, leakBytesPerIteration = 10 * FullFrameBytes):
      () =>
        Image
          .reading(png) { src =>
            for _ <- 1 to 10 do src.copy.gray.close()
          }
          .orFail

  test("Camera.foreach + recordTo round trip releases every decoded and transformed frame"):
    // recordTo clones each 320×240×3 frame (230,400 B) into an owned Image and closes it after the write.
    // A retained clone per frame leaks 30 × 230,400 = 6,912,000 B per round trip; 100 round trips leak
    // 691.2 MB = 659.2 MiB.
    LeakAssertions.assertBounded(
      "Camera.recordTo",
      n = 100,
      leakBytesPerIteration = FrameCount * ClipFrameBytes
    ): () =>
      val camera = Camera.openFile(avi).orFail
      try
        val written = camera.recordTo(reEncoded, attemptsPerFrame = 1)(identity).orFail
        assertEquals(written, FrameCount.toLong)
      finally camera.close()

  test("zio processFrames releases every clone"):
    // processFrames clones each 320×240×3 frame (230,400 B) inside its bracket and releases it before the
    // result is emitted. A clone that survived the bracket leaks 30 × 230,400 = 6,912,000 B per run; 100
    // runs leak 691.2 MB = 659.2 MiB.
    import scalacv.zio.processFrames
    LeakAssertions.assertBounded(
      "zio processFrames",
      n = 100,
      leakBytesPerIteration = FrameCount * ClipFrameBytes
    ): () =>
      Video
        .open(avi)
        .orFail
        .use: capture =>
          val processed =
            runZio(processFrames(capture, attemptsPerFrame = 1)(frame => ZIO.succeed(frame.rows)).runCount)
          assertEquals(processed, FrameCount.toLong)

  test("Animation.frames closes the canvases it already rendered when a later frame throws"):
    // Frames 0-2 are rendered before frame 3 throws. A regression that dropped them would leak at least one
    // 640×480×3 canvas (921,600 B) per call: 921,600 × 200 = 184.3 MB = 175.8 MiB.
    LeakAssertions.assertBounded(
      "Animation.frames error path",
      n = 200,
      leakBytesPerIteration = FullFrameBytes
    ): () =>
      intercept[IllegalStateException](Animation.frames(5, FullWidth, FullHeight)(throwingAtFrame3)): Unit

  test("Animation.gif closes the canvases it already rendered when a later frame throws"):
    // The gif twin of the frames workload: same three rendered canvases, same 175.8 MiB for one leaked canvas.
    LeakAssertions.assertBounded("Animation.gif error path", n = 200, leakBytesPerIteration = FullFrameBytes):
      () =>
        intercept[IllegalStateException](
          Animation.gif(gifOut, 5, FullWidth, FullHeight)(throwingAtFrame3)
        ): Unit

  test("Animation.record closes every canvas it streams through the recorder"):
    // record renders one 640×480×3 canvas (921,600 B) per frame and closes it after the write. A retained
    // canvas per frame leaks 3 × 921,600 = 2,764,800 B per recording; 100 recordings leak 276.5 MB = 263.7 MiB.
    LeakAssertions.assertBounded("Animation.record", n = 100, leakBytesPerIteration = 3 * FullFrameBytes):
      () =>
        assertEquals(
          Animation.record(recorded, 3, FullWidth, FullHeight)(i => Picture.dot(Point(10 + i * 10, 10))),
          Right(3L)
        )
