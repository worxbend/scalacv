package scalacv.bench

import scala.util.Using

import org.opencv.core.Core

import scalacv.*

/** Measures explicit undistortion-map reuse, including its one-off preparation cost separately. All timed
  * frame calls allocate and release their own output, just like the one-shot baseline. Hash comparison is
  * outside the timed loop and aborts the benchmark on any pixel difference.
  *
  * Run: `./mill benchmarks.runMain scalacv.bench.UndistortBench`
  */
object UndistortBench:

  private val Warmup = 200
  private val Samples = 800
  private val PrepareWarmup = 100
  private val PrepareSamples = 300

  /** Bytes per pixel of the prepared maps: a 4-byte map1 (CV_16SC2) plus a 2-byte map2 (CV_16UC1). */
  private val MapBytesPerPixel = 4 + 2

  def main(args: Array[String]): Unit =
    OpenCv.load()
    // Avoid measuring native worker scheduling instead of the removed calibration/map construction.
    // This setting belongs to the standalone benchmark, never to Undistorter itself.
    Bench.withNativeThreads(1):
      val threads = Core.getNumThreads()
      println(s"OpenCV ${Core.VERSION}; native threads=$threads; warmup=$Warmup; samples=$Samples")
      for size <- BenchImages.BelowUhd do benchmarkSize(size.width, size.height)

  /** Verifies prepared output matches the one-shot path at one frame size, then times both. */
  private def benchmarkSize(width: Int, height: Int): Unit =
    val size = Size(width, height)
    val calibration = syntheticLens(width, height)
    Managed.use(BenchImages.scene(width, height)): src =>
      Using.resource(Undistorter.prepare(calibration, size)): prepared =>
        Bench.requireIdentical(
          s"${width}x$height",
          "baseline" -> src.undistorted(calibration).use(PixelHash.of),
          "prepared" -> prepared(src).use(PixelHash.of)
        )
        println(s"${width}x$height maps=${width.toLong * height * MapBytesPerPixel} bytes")
        val preparation =
          Bench.measure(
            s"${width}x$height prepare+close",
            warmup = PrepareWarmup,
            iterations = PrepareSamples
          ):
            Using.resource(Undistorter.prepare(calibration, size))(p => Bench.blackhole(p.size.width.toInt))
        val baseline = Bench.measure(s"${width}x$height one-shot", warmup = Warmup, iterations = Samples):
          Bench.consume(src.undistorted(calibration))
        val reused = Bench.measure(s"${width}x$height prepared", warmup = Warmup, iterations = Samples):
          Bench.consume(prepared(src))
        Bench.report(s"undistort ${width}x$height", Seq(preparation, baseline, reused))
        printVerdict(preparation, baseline, reused)

  /** Focal-length and principal-point fractions of the frame, and the distortion of a mild wide-angle lens.
    */
  private val FxPerWidth = 0.83
  private val FyPerWidth = 0.81
  private val CxPerWidth = 0.47
  private val CyPerHeight = 0.53
  private val LensDistortion = Vector(-0.21, 0.04, 0.003, -0.002, 0.01)

  /** A synthetic wide-angle lens scaled to a `width` x `height` frame. */
  private def syntheticLens(width: Int, height: Int): Intrinsics =
    Intrinsics(
      fx = width * FxPerWidth,
      fy = width * FyPerWidth,
      cx = width * CxPerWidth,
      cy = height * CyPerHeight,
      distortion = LensDistortion
    )

  /** Prints the prepared path's speedup, latency reduction and how many frames amortize its preparation. */
  private def printVerdict(preparation: Bench.Result, baseline: Bench.Result, reused: Bench.Result): Unit =
    val saved = baseline.meanNs - reused.meanNs
    val speedup = baseline.meanNs / reused.meanNs
    val reduction = reused.reductionPercentFrom(baseline)
    println(f"speedup=$speedup%.2fx; frame latency reduction=$reduction%.1f%%")
    if saved > 0 then
      println(f"prepare+close amortized after ${math.ceil(preparation.meanNs / saved)}%.0f frames")
    else println("No steady-state win in this run; do not claim an optimization win.")
