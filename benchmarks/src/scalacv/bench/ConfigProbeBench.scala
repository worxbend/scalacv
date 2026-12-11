package scalacv.bench

import org.opencv.core.Core

import scalacv.*

/** Probes the OpenCV runtime configuration and measures how a heavy, internally-parallel op (bilateral
  * filter) scales with `Core.setNumThreads`. This is the evidence behind the thread-pool guidance in
  * `docs/mdoc/performance.md` — it does not change any library code.
  *
  * Its numbers are deliberately not published: thread scaling is a property of the machine, not of the
  * library, so `docs/mdoc/benchmark-results.md` (the standing record for every other benchmark here) tells
  * readers to run this one themselves rather than quoting one machine's answer.
  *
  * Run: `./mill benchmarks.runMain scalacv.bench.ConfigProbeBench`
  */
object ConfigProbeBench:

  private val ProbeWidth = 1280
  private val ProbeHeight = 720
  private val BilateralDiameter = 9
  private val BilateralSigma = 75.0

  def main(args: Array[String]): Unit =
    OpenCv.load()

    println("=== OpenCV runtime configuration (defaults) ===")
    println(s"useOptimized   = ${Core.useOptimized}")
    println(s"getNumThreads  = ${Core.getNumThreads}")
    println(s"getNumberOfCPUs= ${Core.getNumberOfCPUs}")
    println("buildInfo (parallel/IPP lines):")
    Core.getBuildInformation.linesIterator
      .filter(l => l.contains("Parallel") || l.contains("IPP") || l.contains("OpenCL"))
      .foreach(l => println(s"  ${l.trim}"))

    // Bilateral filter is compute-heavy and internally parallel — a good probe for thread scaling.
    // Restored, as the other thread-pinning benches do: a throwing measurement must not leave the process on
    // the last probed thread count.
    Managed.use(BenchImages.scene(ProbeWidth, ProbeHeight)): src =>
      Bench.restoringNativeThreads:
        val threadCounts = Seq(1, 2, 4, Core.getNumberOfCPUs)
        val results = threadCounts.distinct.map: t =>
          Core.setNumThreads(t)
          Bench.measure(
            s"bilateralFilter ${ProbeWidth}x$ProbeHeight threads=$t",
            warmup = 30,
            iterations = 120
          ):
            Bench.consume(src.bilateralFilter(BilateralDiameter, BilateralSigma, BilateralSigma))
        Bench.report("thread scaling (bilateralFilter)", results)
