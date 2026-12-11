package scalacv.bench

import org.opencv.core.{CvType, Mat, Point as CvPoint, Scalar as CvScalar}
import org.opencv.imgproc.Imgproc

import scalacv.{Managed, Mats}

/** Deterministic fixtures for the benchmarks — generated from a fixed seed so a run on any machine sees the
  * same pixels, and so the pixel-exact differ has something stable to hash. No image assets ship in this repo
  * (see `examples/Fixtures`), so everything is drawn or filled programmatically.
  */
object BenchImages:

  val Vga: FrameSize = FrameSize(640, 480)

  val FullHd: FrameSize = FrameSize(1920, 1080)

  val Uhd: FrameSize = FrameSize(3840, 2160)

  /** The VGA, Full HD and 4K UHD frame sizes most benchmarks sweep. */
  val StandardSizes: Seq[FrameSize] = Seq(Vga, FullHd, Uhd)

  /** [[StandardSizes]] without 4K UHD, for benchmarks too slow to sweep it. */
  val BelowUhd: Seq[FrameSize] = Seq(Vga, FullHd)

  /** Number of filled rectangles [[scene]] draws. */
  private val ShapeCount = 12

  /** Smallest side, in pixels, of a [[scene]] rectangle. */
  private val MinShapeSide = 20

  /** A deterministic BGR scene of the given size with hard edges and gradients — realistic input for
    * colour/edge/resize pipelines. Caller owns the returned Mat; a failed draw releases it before rethrowing.
    */
  def scene(width: Int, height: Int): Mat =
    Mats.fillNative("BenchImages.scene")(Mat(height, width, CvType.CV_8UC3, CvScalar(30, 40, 50))): m =>
      // A handful of filled shapes so the image is neither flat nor random noise. The prime multipliers
      // scatter the corners and sides across the frame without a visible period at any standard size.
      for i <- 0 until ShapeCount do
        val x = (i * 6151) % width
        val y = (i * 2749) % height
        val w = MinShapeSide + (i * 37) % (width / 3 + 1)
        val h = MinShapeSide + (i * 53) % (height / 3 + 1)
        Imgproc.rectangle(
          m,
          CvPoint(x, y),
          CvPoint(x + w, y + h),
          CvScalar((i * 40) % 256, (i * 90) % 256, (i * 150) % 256),
          Imgproc.FILLED
        )

  /** Fill a Mat of arbitrary type deterministically with a per-pixel ramp (touches every byte). Caller owns
    * the returned Mat; a failed fill releases it before rethrowing.
    */
  def filled(width: Int, height: Int, cvType: Int): Mat =
    Mats.fillNative("BenchImages.filled")(Mat(height, width, cvType)): m =>
      Mats.fill(m, CvScalar(11, 22, 33, 44))
      // A diagonal band so the content is not uniform (matters for depth conversions).
      Imgproc.line(
        m,
        CvPoint(0, 0),
        CvPoint(width, height),
        CvScalar(200, 150, 100, 250),
        math.max(1, height / 20)
      )

  /** A single-channel 8-bit gradient (for LUT/gamma/threshold benchmarks). Caller owns the returned Mat; a
    * failed conversion releases it before rethrowing.
    */
  def gray(width: Int, height: Int): Mat =
    Managed.use(scene(width, height)): bgr =>
      Mats.fillNative("BenchImages.gray")(Mat())(Imgproc.cvtColor(bgr, _, Imgproc.COLOR_BGR2GRAY))

/** A frame's pixel dimensions. */
final case class FrameSize(width: Int, height: Int)
