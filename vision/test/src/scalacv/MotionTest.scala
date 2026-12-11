package scalacv

import scala.util.Using

import org.opencv.core as cv
import org.opencv.core.{CvType, Mat}
import org.opencv.imgproc.Imgproc

import scalacv.Rejects.rejects
import scalacv.TestEither.{leftOrFail, orFail}
import scalacv.vision.*

/** [[MotionDetector]] on synthetic frames: a static grey scene with a white square that we move. No camera
  * needed — the detector is fed hand-built [[Image]]s and, for the stream path, JPEG bytes.
  */
class MotionTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private val Width = 160
  private val Height = 120

  /** A grey `w`×`h` scene with a 20×20 white square whose left edge is at `squareX`. */
  private def frameSized(w: Int, h: Int, squareX: Int): Image =
    val m = Mat(h, w, CvType.CV_8UC3, cv.Scalar(60, 60, 60))
    Cleanup.releasingOnFailure(m.release()):
      Imgproc.rectangle(m, cv.Point(squareX, 40), cv.Point(squareX + 20, 60), cv.Scalar(240, 240, 240), -1)
      Image.wrap(Managed(m))

  /** A grey scene with a 20×20 white square whose left edge is at `squareX`. */
  private def frameWith(squareX: Int): Image = frameSized(Width, Height, squareX)

  /** Feeds one frame (detect borrows it) and closes it. */
  private def motionOf(d: MotionDetector, squareX: Int): Motion =
    val f = frameWith(squareX)
    try d.detect(f)
    finally f.close()

  private def jpegOf(squareX: Int): Array[Byte] =
    // bytes consumes and closes the frame, so there is nothing left to release here
    frameWith(squareX).bytes(".jpg").orFail

  test("frame differencing: first frame is a baseline, a still scene stays still, a moved object is motion"):
    val d = MotionDetector.frameDifference(minArea = 50)
    try
      assert(!motionOf(d, 20).moving, "the first frame is the baseline")
      assert(!motionOf(d, 20).moving, "an unchanged scene is not motion")
      val moved = motionOf(d, 90)
      assert(moved.moving, s"a moved object should register motion, ratio=${moved.ratio}")
      assert(moved.regionCount >= 1, "the moved object should produce at least one region")
      assert(moved.largest.exists(_.area >= 50), "the largest region should clear minArea")
    finally d.close()

  test("detect decodes JPEG bytes straight off a stream"):
    val d = MotionDetector.frameDifference(minArea = 50)
    try
      assert(!d.detect(jpegOf(20)).orFail.moving, "first JPEG is the baseline")
      val moved = d.detect(jpegOf(90)).orFail
      assert(moved.moving, s"a moved object in JPEG should register motion, ratio=${moved.ratio}")
    finally d.close()

  test("detect on non-image bytes is a Left, not a throw"):
    val d = MotionDetector.frameDifference()
    try
      d.detect(Array[Byte](1, 2, 3)).leftOrFail match
        case _: CvError.DecodeFailed => ()
        case other => fail(s"expected DecodeFailed, got $other", other)
    finally d.close()

  test("reset drops the baseline so the next frame is fresh"):
    val d = MotionDetector.frameDifference(minArea = 50)
    try
      motionOf(d, 20) // baseline
      assert(motionOf(d, 90).moving) // motion vs the baseline
      d.reset()
      assert(!motionOf(d, 90).moving, "after reset, the next frame is a fresh baseline")
    finally d.close()

  test("frame differencing rejects a 16-bit frame without installing it as the baseline"):
    val d = MotionDetector.frameDifference(minArea = 50)
    try
      Using
        .Manager: use =>
          val first = use(Image.wrap(Managed(Mat(Height, Width, CvType.CV_16UC1, cv.Scalar.all(0)))))
          val second = use(Image.wrap(Managed(Mat(Height, Width, CvType.CV_16UC1, cv.Scalar.all(9000)))))
          rejects("the frame must be 8-bit, got CV_16UC1")(d.detect(first))
          rejects("the frame must be 8-bit, got CV_16UC1")(d.detect(second))
        .get
      // Had the 16-bit frame become the baseline, this 8-bit one would fail absdiff's type check instead.
      assert(!motionOf(d, 90).moving, "with no baseline installed, the next 8-bit frame is the baseline")
    finally d.close()

  test("background subtraction warms up on a static scene, then flags a new object"):
    val d = MotionDetector.backgroundSubtraction(minArea = 50, history = 20)
    try
      for _ <- 0 until 15 do motionOf(d, 20) // let the model learn the static scene
      assert(!motionOf(d, 20).moving, "the learned static scene is not motion")
      val moved = motionOf(d, 95)
      assert(moved.moving, s"a new foreground object should be motion, ratio=${moved.ratio}")
    finally d.close()

  test("background subtraction reset on a live detector relearns the scene from scratch"):
    val d = MotionDetector.backgroundSubtraction(minArea = 50, history = 20)
    try
      for _ <- 0 until 15 do motionOf(d, 20)
      d.reset()
      for _ <- 0 until 15 do motionOf(d, 20) // the fresh model learns the static scene again
      assert(!motionOf(d, 20).moving, "after reset and warm-up, the still scene is not motion")
      val moved = motionOf(d, 95)
      assert(moved.moving, s"after reset, a new foreground object is motion, ratio=${moved.ratio}")
    finally d.close()

  test("a frame of another size throws NativeCall and keeps the previous baseline"):
    val d = MotionDetector.frameDifference(minArea = 50)
    try
      assert(!motionOf(d, 20).moving, "the first frame is the baseline")
      // A differently sized frame cannot be diffed against the baseline: absdiff throws (surfaced as the
      // boundary CvError.NativeCall), and leaking `current` there would have both stranded that frame and
      // left the detector wedged.
      val odd = frameSized(Width + 40, Height + 40, 20)
      try intercept[CvError.NativeCall](d.detect(odd))
      finally odd.close()
      // The baseline survived and nothing was left half-swapped: a correctly sized frame still detects.
      val moved = motionOf(d, 90)
      assert(moved.moving, s"after the mismatch the detector still works, ratio=${moved.ratio}")
    finally d.close()

  test("frame differencing refuses to detect after close instead of silently re-arming"):
    // A closed detector that accepted the next frame would retain it as a new baseline that nothing releases
    // — a full-frame native leak until GC. ObjectTracker already throws for exactly this reason.
    val d = MotionDetector.frameDifference(minArea = 50)
    try
      assert(!motionOf(d, 20).moving, "the first frame is the baseline")
      d.close()
      val e = intercept[IllegalStateException](motionOf(d, 20))
      assert(e.getMessage.contains("closed"), e.getMessage)
      d.reset() // reset stays legal after close
      d.close() // and close stays idempotent
    finally d.close()

  test("minArea drops every region while ratio still counts the changed pixels"):
    Using.resource(MotionDetector.frameDifference(minArea = Width * Height)): d =>
      motionOf(d, 20): Unit // baseline
      val moved = motionOf(d, 90)
      assertEquals(moved.regions, Seq.empty, "no blob can reach a whole-frame minArea")
      assert(moved.ratio > 0, s"the moved square's pixels still count towards the ratio, got ${moved.ratio}")
      assert(moved.moving, s"the ratio alone decides moving, ratio=${moved.ratio}")

  test("a motionRatio of 1.0 keeps moving false unless the whole frame changes"):
    Using.resource(MotionDetector.frameDifference(minArea = 50, motionRatio = 1.0)): d =>
      motionOf(d, 20): Unit // baseline
      val moved = motionOf(d, 90)
      assert(moved.ratio > 0 && moved.ratio < 1, s"only the square changed, ratio=${moved.ratio}")
      assert(moved.regionCount >= 1, "the moved square is still reported as a region")
      assert(!moved.moving, s"a partial change cannot reach a ratio of 1, ratio=${moved.ratio}")

  test("background subtraction stays closed when reset after close"):
    // reset used to build a fresh MOG2 and re-arm a closed detector, leaking the model it installed.
    val d = MotionDetector.backgroundSubtraction()
    d.close()
    d.reset()
    val e = intercept[IllegalStateException](motionOf(d, 20))
    assert(e.getMessage.contains("closed"), e.getMessage)
    d.close() // close stays idempotent

  test("frameDifference rejects a blur radius whose kernel side would overflow Int"):
    // `radius * 2 + 1` wraps negative past (Int.MaxValue - 1) / 2; without the guard the factory accepts the
    // radius and the first `detect` fails with a misleading "a Size cannot be negative".
    rejects("1073741824")(MotionDetector.frameDifference(blurRadius = 1 << 30))
    MotionDetector.frameDifference(blurRadius = (Int.MaxValue - 1) / 2).close() // the largest legal radius

  test("frame differencing rejects a 2-channel frame with IllegalArgumentException, not a native error"):
    Using.Manager { use =>
      val d = use(MotionDetector.frameDifference())
      val twoChannel = use(Image.wrap(Managed(Mat(Height, Width, CvType.CV_8UC2, cv.Scalar(0, 0)))))
      rejects("2 channels")(d.detect(twoChannel))
    }.get

  test("frameDifference rejects out-of-range parameters and accepts the boundaries"):
    val rejected = Seq[(String, () => MotionDetector)](
      "threshold must be in [0, 255]" -> (() => MotionDetector.frameDifference(threshold = -1)),
      "threshold must be in [0, 255]" -> (() => MotionDetector.frameDifference(threshold = 256)),
      "minArea cannot be negative" -> (() => MotionDetector.frameDifference(minArea = -1)),
      "motionRatio must be in [0, 1]" -> (() => MotionDetector.frameDifference(motionRatio = -0.1)),
      "motionRatio must be in [0, 1]" -> (() => MotionDetector.frameDifference(motionRatio = 1.1)),
      "motionRatio must be in [0, 1]" -> (() => MotionDetector.frameDifference(motionRatio = Double.NaN)),
      "blurRadius cannot be negative" -> (() => MotionDetector.frameDifference(blurRadius = -1))
    )
    for (fragment, build) <- rejected do rejects(fragment)(build())
    MotionDetector.frameDifference(threshold = 0, minArea = 0, motionRatio = 0).close()
    MotionDetector.frameDifference(threshold = 255, motionRatio = 1).close()

  test("backgroundSubtraction rejects out-of-range parameters and accepts the boundaries"):
    val rejected = Seq[(String, () => MotionDetector)](
      "history must be at least 1" -> (() => MotionDetector.backgroundSubtraction(history = 0)),
      "minArea cannot be negative" -> (() => MotionDetector.backgroundSubtraction(minArea = -1)),
      "motionRatio must be in [0, 1]" -> (() => MotionDetector.backgroundSubtraction(motionRatio = 2))
    )
    for (fragment, build) <- rejected do rejects(fragment)(build())
    MotionDetector.backgroundSubtraction(history = 1, minArea = 0, motionRatio = 1).close()

  test("Motion.still is no motion"):
    assert(!Motion.still.moving)
    assertEquals(Motion.still.regionCount, 0)
