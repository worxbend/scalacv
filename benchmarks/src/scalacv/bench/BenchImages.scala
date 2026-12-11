package scalacv.bench

import org.opencv.core.{CvType, Mat, Point as CvPoint, Scalar as CvScalar}
import org.opencv.imgproc.Imgproc

import scalacv.{Cleanup, Managed}

/** Deterministic fixtures for the benchmarks — generated from a fixed seed so a run on any machine sees the
  * same pixels, and so the pixel-exact differ has something stable to hash. No image assets ship in this repo
  * (see `examples/Fixtures`), so everything is drawn or filled programmatically.
  */
object BenchImages:

  /** VGA, as (width, height). */
  val Vga: (Int, Int) = 640 -> 480

  /** Full HD, as (width, height). */
  val FullHd: (Int, Int) = 1920 -> 1080

  /** 4K UHD, as (width, height). */
  val Uhd: (Int, Int) = 3840 -> 2160

  /** The VGA, Full HD and 4K UHD frame sizes, as (width, height), most benchmarks sweep. */
  val StandardSizes: Seq[(Int, Int)] = Seq(Vga, FullHd, Uhd)

  /** [[StandardSizes]] without 4K UHD, for benchmarks too slow to sweep it. */
  val BelowUhd: Seq[(Int, Int)] = Seq(Vga, FullHd)

  /** Number of filled rectangles [[scene]] draws. */
  private val ShapeCount = 12

  /** Smallest side, in pixels, of a [[scene]] rectangle. */
  private val MinShapeSide = 20

  /** A deterministic BGR scene of the given size with hard edges and gradients — realistic input for
    * colour/edge/resize pipelines. Caller owns the returned Mat; a failed draw releases it before rethrowing.
    */
  def scene(width: Int, height: Int): Mat =
    val m = Mat(height, width, CvType.CV_8UC3, CvScalar(30, 40, 50))
    Cleanup.releasingOnFailure(m.release()):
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
      m

  /** Fill a Mat of arbitrary type deterministically with a per-pixel ramp (touches every byte). Caller owns
    * the returned Mat; a failed fill releases it before rethrowing.
    */
  def filled(width: Int, height: Int, cvType: Int): Mat =
    val m = Mat(height, width, cvType)
    Cleanup.releasingOnFailure(m.release()):
      m.setTo(CvScalar(11, 22, 33, 44))
      // A diagonal band so the content is not uniform (matters for depth conversions).
      Imgproc.line(
        m,
        CvPoint(0, 0),
        CvPoint(width, height),
        CvScalar(200, 150, 100, 250),
        math.max(1, height / 20)
      )
      m

  /** A single-channel 8-bit gradient (for LUT/gamma/threshold benchmarks). Caller owns the returned Mat. */
  def gray(width: Int, height: Int): Mat =
    Managed.use(scene(width, height)): bgr =>
      val g = Mat()
      Cleanup.releasingOnFailure(g.release()):
        Imgproc.cvtColor(bgr, g, Imgproc.COLOR_BGR2GRAY)
        g
