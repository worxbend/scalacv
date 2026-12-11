package scalacv

import scala.util.Using

import org.opencv.core.{CvType, Mat, Point as CvPoint, Scalar as CvScalar}
import org.opencv.imgproc.Imgproc

import scalacv.Rejects.rejects
import scalacv.vision.*

/** Stereo depth and obstacle detection. `Obstacles.fromDisparity` is exercised on a hand-built disparity map
  * (brightness = nearness), which is deterministic; `StereoDepth.disparity` is checked for its output shape
  * and its preconditions, since SGBM's exact values on a synthetic pair are not a stable thing to assert.
  * Fixtures are drawn, not loaded — there is no test image in this repo by design.
  */
class DepthTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private val (rows, cols) = (120, 160)

  private def canvas(channels: Int): Mat =
    Mat.zeros(rows, cols, if channels == 1 then CvType.CV_8UC1 else CvType.CV_8UC3)

  private def fillRect(m: Mat, r: Rect, value: Double): Unit =
    Imgproc.rectangle(
      m,
      CvPoint(r.x.toDouble, r.y.toDouble),
      CvPoint((r.x + r.width - 1).toDouble, (r.y + r.height - 1).toDouble),
      CvScalar(value, value, value),
      -1 // FILLED
    )

  test("a bright near-field block is reported as an obstacle, a dark map has none"):
    val disparity = Image.wrap(Managed(canvas(1)))
    try
      fillRect(disparity.mat, Rect(40, 30, 60, 50), 255) // maximally near
      val obstacles = Obstacles.fromDisparity(disparity, minNearness = 0.5, minArea = 100)
      assert(obstacles.nonEmpty, "a full-brightness block should exceed minNearness")
      assertEqualsDouble(obstacles.head.nearness, 1.0, 0.05)
      assert(obstacles.head.region.area >= 100, s"region too small: ${obstacles.head.region}")
    finally disparity.close()

    val dark = Image.wrap(Managed(canvas(1)))
    try assertEquals(Obstacles.fromDisparity(dark), Seq.empty[Obstacle])
    finally dark.close()

  test("obstacles come back sorted nearest-first"):
    val disparity = Image.wrap(Managed(canvas(1)))
    try
      fillRect(disparity.mat, Rect(10, 10, 40, 40), 140) // just over the 0.5 cutoff
      fillRect(disparity.mat, Rect(100, 60, 40, 40), 255) // nearer
      val obstacles = Obstacles.fromDisparity(disparity, minNearness = 0.5, minArea = 50)
      assertEquals(obstacles.size, 2)
      assert(obstacles(0).nearness >= obstacles(1).nearness, "not sorted nearest-first")
    finally disparity.close()

  test("fromDisparity validates its ranges"):
    val disparity = Image.wrap(Managed(canvas(1)))
    try
      rejects("minNearness must be in [0, 1], got 1.5")(Obstacles.fromDisparity(disparity, minNearness = 1.5))
      rejects("minArea cannot be negative, got -1")(Obstacles.fromDisparity(disparity, minArea = -1))
    finally disparity.close()

  test("a thin diagonal obstacle reads its own nearness, not that of its mostly empty bounding box"):
    // The line's bounding box is the whole 100x100 map, of which the line is 1%: averaged over the box the
    // obstacle read as ~0.01, below the very minNearness that let it through.
    val disparity = Image.wrap(Managed(Mat.zeros(100, 100, CvType.CV_8UC1)))
    try
      Imgproc.line(disparity.mat, CvPoint(0, 0), CvPoint(99, 99), CvScalar(255))
      val obstacles = Obstacles.fromDisparity(disparity, minNearness = 0.5, minArea = 200)
      assert(obstacles.nonEmpty, "the diagonal line's bounding box clears minArea")
      assert(obstacles.forall(_.nearness >= 0.5), s"every obstacle must be at least minNearness: $obstacles")
    finally disparity.close()

  test("fromDisparity rejects a disparity map that is not 8-bit single-channel"):
    val wide = Image.wrap(Managed(Mat.zeros(rows, cols, CvType.CV_16UC1)))
    try rejects("must be CV_8UC1, got CV_16UC1")(Obstacles.fromDisparity(wide))
    finally wide.close()

  test("disparity of a rectified pair is an 8-bit single-channel map of the same size"):
    Using.Manager { use =>
      val left = use(Image.wrap(Managed(canvas(3))))
      val right = use(Image.wrap(Managed(canvas(3))))
      fillRect(left.mat, Rect(30, 30, 60, 40), 200)
      fillRect(right.mat, Rect(22, 30, 60, 40), 200) // shifted left by 8 px — a positive disparity
      val disp = use(StereoDepth.disparity(left, right, numDisparities = 16, blockSize = 5))
      assertEquals((disp.width, disp.height), (cols, rows))
      assertEquals(disp.mat.channels, 1)
      assertEquals(disp.mat.depth, CvType.CV_8U)
    }.get

  test("disparity rejects a bad range, an even block, and a mismatched pair"):
    Using.Manager { use =>
      val l = use(Image.wrap(Managed(canvas(3))))
      val r = use(Image.wrap(Managed(canvas(3))))
      val wide = use(Image.wrap(Managed(Mat.zeros(rows, cols + 40, CvType.CV_8UC3))))
      rejects("numDisparities must be a positive multiple of 16, got 63")(
        StereoDepth.disparity(l, r, numDisparities = 63)
      )
      rejects("blockSize must be odd and ≥ 3, got 4")(StereoDepth.disparity(l, r, blockSize = 4))
      rejects("the stereo pair must match in size")(StereoDepth.disparity(l, wide))
    }.get
