package scalacv.bench

import java.lang.management.ManagementFactory

import scala.util.{Random, Using}

import com.sun.management.ThreadMXBean as SunThreadMXBean
import org.opencv.core.Core

import scalacv.*
import scalacv.vision.*

/** Count-only loop scoring versus the sorted correspondence API. Detection is outside timing: both paths
  * repeatedly borrow the same real ORB descriptors, as loop detection does for stored keyframes. Includes the
  * default 500-feature budget and a larger 2000-feature case. No descriptor-result cache is involved.
  *
  * Run: `./mill benchmarks.runMain scalacv.bench.FeaturesCountBench`
  */
object FeaturesCountBench:

  private val SceneSeed = 7481L
  private val SceneWidth = 960
  private val SceneHeight = 720
  private val SceneBackground = Scalar(20, 20, 20)
  private val BlockCount = 450

  /** Inset, in pixels, of the region block corners are scattered over. */
  private val BlockMargin = 40
  private val BlockSpreadX = 850
  private val BlockSpreadY = 610
  private val MinBlockSide = 4

  /** Exclusive bound of the random extra added to [[MinBlockSide]]. */
  private val BlockSideRange = 25

  /** The offset of the second scene, so the two share content without being identical. */
  private val ShiftX = 5
  private val ShiftY = 3

  /** The seeded block scene, every block offset by `(ox, oy)`. Caller owns the returned Image. */
  private def scene(ox: Int, oy: Int): Image =
    val random = Random(SceneSeed)
    val blocks = Vector.fill(BlockCount)(
      Rect(
        BlockMargin + random.nextInt(BlockSpreadX) + ox,
        BlockMargin + random.nextInt(BlockSpreadY) + oy,
        MinBlockSide + random.nextInt(BlockSideRange),
        MinBlockSide + random.nextInt(BlockSideRange)
      )
    )
    Image.blank(SceneWidth, SceneHeight, SceneBackground).drawRects(blocks, Scalar.White, Thickness.Filled)

  /** Runs `body` on the unshifted scene and the scene shifted by `(ShiftX, ShiftY)`, closing both after. */
  private def withShiftedScenes[A](body: (Image, Image) => A): A =
    Using
      .Manager: use =>
        val aImage = use(scene(0, 0))
        val bImage = use(scene(ShiftX, ShiftY))
        body(aImage, bImage)
      .get

  /** FNV-1a 64-bit offset basis and prime. */
  private val FnvOffsetBasis = 0xcbf29ce484222325L
  private val FnvPrime = 0x100000001b3L

  private def fnv1a(counts: Seq[Int]): Long =
    counts.foldLeft(FnvOffsetBasis)((h, count) => (h ^ count.toLong) * FnvPrime)

  /** An ORB feature budget and the timed iterations it gets. */
  private final case class Budget(features: Int, iterations: Int)

  /** The default 500-feature ORB budget, timed with more iterations because each call is cheaper; then a
    * larger 2000-feature budget, to show how the saving scales with descriptor count.
    */
  private val Budgets = Seq(Budget(500, 2000), Budget(2000, 500))

  /** Untimed calls of each path before timing either. */
  private val WarmupCalls = 500

  /** Calls averaged per path for the JVM allocation figure. */
  private val AllocationSamples = 100

  private val Thresholds = Seq(-1f, 0f, 16f, 32f, 64f, 128f, Float.PositiveInfinity, Float.NaN)

  /** Proves the count-only path agrees with `matches(...).size` at every threshold, outside timing. */
  private def verify(a: Descriptors, b: Descriptors, budget: Int): Unit =
    val baseline = Thresholds.map(Features.matches(a, b, _).size)
    val counted = Thresholds.map(Features.countMatches(a, b, _))
    require(baseline == counted, s"count mismatch: $baseline != $counted")
    require(
      Features.countMatches(a, b) > 0,
      "the shifted scene must have matches at the default threshold"
    )
    println(s"budget=$budget descriptors=${a.size}/${b.size} thresholds=${Thresholds.mkString(",")}")
    println(s"counts=${counted.mkString(",")} equivalence=true")
    println(f"baseline-hash=0x${fnv1a(baseline)}%016x count-hash=0x${fnv1a(counted)}%016x")

  /** The baseline path: the full sorted correspondence list, reduced to its size. */
  private def sortedPath(a: Descriptors, b: Descriptors): Int = Features.matches(a, b).size

  /** The optimized path: the count-only scorer. */
  private def countPath(a: Descriptors, b: Descriptors): Int = Features.countMatches(a, b)

  private def elapsed(body: => Int): Long =
    val start = System.nanoTime()
    Bench.blackhole(body)
    System.nanoTime() - start

  /** Times both paths in alternating pairs and reports them with the paired saving. */
  private def time(a: Descriptors, b: Descriptors, budget: Budget): Unit =
    // Warm both paths together before timing either.
    for _ <- 0 until WarmupCalls do
      Bench.blackhole(sortedPath(a, b))
      Bench.blackhole(countPath(a, b))

    val iterations = budget.iterations
    val sortedSamples = new Array[Long](iterations)
    val countSamples = new Array[Long](iterations)

    // Alternate order within every pair, rather than running long blocks that confound host load drift.
    for i <- 0 until iterations do
      if i % 2 == 0 then
        sortedSamples(i) = elapsed(sortedPath(a, b))
        countSamples(i) = elapsed(countPath(a, b))
      else
        countSamples(i) = elapsed(countPath(a, b))
        sortedSamples(i) = elapsed(sortedPath(a, b))

    val sorted = Bench.Result.fromSamples(s"matches.size n=${budget.features}", sortedSamples)
    val count = Bench.Result.fromSamples(s"countMatches n=${budget.features}", countSamples)
    val difference = Bench.Result.fromSamples(
      "paired sorted - count (positive wins)",
      sortedSamples.zip(countSamples).map(_ - _)
    )
    Bench.report(
      s"ORB count-only matching, budget=${budget.features} (alternating pairs)",
      Seq(sorted, count)
    )
    println(f"paired saving=${difference.meanMicros}%.2f µs ± ${difference.ci95Micros}%.2f (95%%)")
    println(f"count reduction=${count.reductionPercentFrom(sorted)}%.2f%%")

  /** Prints the mean JVM bytes each path allocates per call, when the JVM can count them. */
  private def reportAllocation(a: Descriptors, b: Descriptors): Unit =
    ManagementFactory.getThreadMXBean match
      case bean: SunThreadMXBean if bean.isThreadAllocatedMemorySupported =>
        if !bean.isThreadAllocatedMemoryEnabled then bean.setThreadAllocatedMemoryEnabled(true)
        def allocated(body: => Int): Long =
          val before = bean.getCurrentThreadAllocatedBytes()
          Bench.blackhole(body)
          bean.getCurrentThreadAllocatedBytes() - before
        // Interleaved, sorted then count, so both paths see the same JIT and GC state on every sample.
        val (sortedBytes, countBytes) = (0 until AllocationSamples).foldLeft((0L, 0L)) {
          case ((sortedSum, countSum), _) =>
            val sorted = allocated(sortedPath(a, b))
            (sortedSum + sorted, countSum + allocated(countPath(a, b)))
        }
        val sortedPerCall = sortedBytes / AllocationSamples
        val countPerCall = countBytes / AllocationSamples
        println(s"JVM allocated bytes/call: matches.size=$sortedPerCall countMatches=$countPerCall")
      case _ => println("JVM allocation counter unavailable")

  /** Runs `body` on the ORB descriptors of `aImage` and `bImage` at `features`, releasing both after. */
  private def withDescriptors[A](aImage: Image, bImage: Image, features: Int)(
      body: (Descriptors, Descriptors) => A
  ): A =
    Using
      .Manager: descriptors =>
        val a = descriptors(Features.detect(aImage, features))
        val b = descriptors(Features.detect(bImage, features))
        body(a, b)
      .get

  /** Proves the count-only path agrees with `matches(...).size` on the benchmark's shifted scenes at an ORB
    * budget of `features`, outside any timing.
    *
    * @throws IllegalArgumentException
    *   when the counts differ, so a timing of two different computations is never reported.
    */
  private[bench] def verifyEquivalence(features: Int): Unit =
    withShiftedScenes(withDescriptors(_, _, features)(verify(_, _, features)))

  private def compare(a: Descriptors, b: Descriptors, budget: Budget): Unit =
    verify(a, b, budget.features)
    time(a, b, budget)
    reportAllocation(a, b)

  def main(args: Array[String]): Unit =
    OpenCv.load()
    val threads = Core.getNumThreads()
    // Keep native scheduling noise controlled, not hidden: both methods use the same single native thread.
    Bench.withNativeThreads(1):
      println(s"OpenCV threads=${Core.getNumThreads()} (previous=$threads); ORB extraction excluded")
      withShiftedScenes: (aImage, bImage) =>
        for budget <- Budgets do withDescriptors(aImage, bImage, budget.features)(compare(_, _, budget))
