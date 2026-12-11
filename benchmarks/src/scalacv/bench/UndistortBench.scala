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

  private val Sizes = Seq(640 -> 480, 1920 -> 1080)

  def main(args: Array[String]): Unit =
    OpenCv.load()
    // Avoid measuring native worker scheduling instead of the removed calibration/map construction.
    // This setting belongs to the standalone benchmark, never to Undistorter itself.
    Bench.withNativeThreads(1):
      val threads = Core.getNumThreads()
      println(s"OpenCV ${Core.VERSION}; native threads=$threads; warmup=$Warmup; samples=$Samples")
      for (width, height) <- Sizes do benchmarkSize(width, height)

  /** Verifies prepared output matches the one-shot path at one frame size, then times both. */
  private def benchmarkSize(width: Int, height: Int): Unit =
    val size = Size(width, height)
    val calibration = Intrinsics(
      width * 0.83,
      width * 0.81,
      width * 0.47,
      height * 0.53,
      Vector(-0.21, 0.04, 0.003, -0.002, 0.01)
    )
    Managed.use(BenchImages.scene(width, height)): src =>
      Using.resource(Undistorter.prepare(calibration, size)): prepared =>
        val baselineHash = src.undistorted(calibration).use(PixelHash.of)
        val preparedHash = prepared(src).use(PixelHash.of)
        require(baselineHash == preparedHash, s"undistort output differs at ${width}x$height")
        val mapBytes = width.toLong * height * MapBytesPerPixel
        println(s"${width}x$height baseline=$baselineHash prepared=$preparedHash maps=$mapBytes bytes")
        val preparation =
          Bench.measure(
            s"${width}x$height prepare+close",
            warmup = PrepareWarmup,
            iterations = PrepareSamples
          ):
            Using.resource(Undistorter.prepare(calibration, size))(p => Bench.blackhole(p.size.width.toInt))
        val baseline = Bench.measure(s"${width}x$height one-shot", warmup = Warmup, iterations = Samples):
          src.undistorted(calibration).use(m => Bench.blackhole(m.get(0, 0)(0).toLong))
        val reused = Bench.measure(s"${width}x$height prepared", warmup = Warmup, iterations = Samples):
          prepared(src).use(m => Bench.blackhole(m.get(0, 0)(0).toLong))
        Bench.report(s"undistort ${width}x$height", Seq(preparation, baseline, reused))
        val saved = baseline.meanNs - reused.meanNs
        val speedup = baseline.meanNs / reused.meanNs
        val reduction = 100 * saved / baseline.meanNs
        println(f"speedup=$speedup%.2fx; frame latency reduction=$reduction%.1f%%")
        if saved > 0 then
          println(f"prepare+close amortized after ${math.ceil(preparation.meanNs / saved)}%.0f frames")
        else println("No steady-state win in this run; do not claim an optimization win.")
