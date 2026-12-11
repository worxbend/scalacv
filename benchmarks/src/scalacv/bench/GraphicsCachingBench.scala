package scalacv.bench

import scala.util.Using

import scalacv.*
import scalacv.graphs.*

/** Batch layout versus repeated beside/above, plus session metric reuse versus uncached Hershey metrics.
  * Bounds equality and full-scene pixel hashes are asserted outside timing. Layout timings include a final
  * bounds traversal; metric timings model a warm session with repeated labels, not unique-text workloads.
  *
  * Run: `./mill benchmarks.runMain scalacv.bench.GraphicsCachingBench`
  */
object GraphicsCachingBench:

  /** The layout direction under test; each carries its repeated-pair and batch form. */
  private enum Axis(val label: String):
    case Row extends Axis("row")
    case Column extends Axis("column")

    /** Repeated pairwise layout: the baseline. */
    def fold(layout: PictureLayout, items: Seq[Picture]): Picture =
      items.foldLeft(Picture.empty) { (a, b) =>
        this match
          case Row => layout.beside(a, b)
          case Column => layout.above(a, b)
      }

    /** One batch layout call: the optimized form. */
    def batch(layout: PictureLayout, items: Seq[Picture]): Picture =
      this match
        case Row => layout.row(items)
        case Column => layout.column(items)

  /** Font and scale every metric measurement uses. */
  private val MetricFont = Font.Duplex
  private val MetricScale = 0.75

  private val LayoutWarmup = 150
  private val LayoutIterations = 600
  private val MetricWarmup = 1000
  private val MetricIterations = 3000

  /** Margin, in pixels, around a picture rendered for hashing. */
  private val Pad = 8

  private def pixelHash(layout: PictureLayout, picture: Picture): Long =
    val b = layout.bounds(picture).getOrElse(throw IllegalStateException("cannot hash an empty picture"))
    val canvasWidth = b.width.ceil.toInt + 2 * Pad + 1
    val canvasHeight = b.height.ceil.toInt + 2 * Pad + 1
    Using.resource(picture.translate(Pad - b.minX, Pad - b.minY).render(canvasWidth, canvasHeight)): image =>
      PixelHash.of(image.mat)

  private def reportDelta(baseline: Bench.Result, optimized: Bench.Result): Unit =
    val reduction = 100 * (1 - optimized.meanNs / baseline.meanNs)
    val separate = optimized.meanNs + optimized.ci95Ns < baseline.meanNs - baseline.ci95Ns
    println(f"${optimized.name}: reduction=$reduction%.1f%%, non-overlapping 95%% CIs=$separate")

  def main(args: Array[String]): Unit =
    OpenCv.load()
    val plain = new PictureLayout(TextMeasurer.openCv)
    val cache = new TextMetricCache(TextMeasurer.openCv, maxEntries = 64, maxChars = 1024)
    val cached = new PictureLayout(cache)
    val scenes = Seq(
      "shapes" -> (0 until 200).map(i => Picture.circle(Point(20, 20), 5 + i % 7).fillColor(Color.Green)),
      "text" -> (0 until 200).map(i => Picture.text(s"label-${i % 16}", Point(20, 20)).fontScale(0.5))
    )
    val results = Vector.newBuilder[Bench.Result]
    for (kind, items) <- scenes; axis <- Axis.values do
      val label = axis.label
      val reference = axis.fold(plain, items)
      val optimized = axis.batch(plain, items)
      val memoized = axis.batch(cached, items)
      require(plain.bounds(reference) == plain.bounds(optimized), s"$kind $label bounds differ")
      require(plain.bounds(reference) == cached.bounds(memoized), s"$kind $label cached bounds differ")
      val hash = pixelHash(plain, reference)
      require(pixelHash(plain, optimized) == hash, s"$kind $label pixels differ")
      require(pixelHash(cached, memoized) == hash, s"$kind $label cached pixels differ")
      println(s"$kind $label n=${items.size}: equal bounds=${plain.bounds(reference)}, pixel hash=$hash")
      val baseline =
        Bench.measure(s"$kind $label fold + bounds", warmup = LayoutWarmup, iterations = LayoutIterations):
          Bench.blackhole(plain.bounds(axis.fold(plain, items)).hashCode)
      val batched =
        Bench.measure(s"$kind $label batch + bounds", warmup = LayoutWarmup, iterations = LayoutIterations):
          Bench.blackhole(plain.bounds(axis.batch(plain, items)).hashCode)
      results += baseline
      results += batched
      reportDelta(baseline, batched)
      if kind == "text" then
        val reused =
          Bench.measure(
            s"$kind $label batch cached + bounds",
            warmup = LayoutWarmup,
            iterations = LayoutIterations
          ):
            Bench.blackhole(cached.bounds(axis.batch(cached, items)).hashCode)
        results += reused
        reportDelta(batched, reused)

    val texts = (0 until 256).map(i => s"session-label-${i % 16}")
    cache.clear()
    texts.foreach { text =>
      val memoized = cache.measure(text, MetricFont, MetricScale)
      require(memoized == TextMeasurer.openCv.measure(text, MetricFont, MetricScale))
    }
    val uncached =
      Bench.measure("256 uncached text metrics", warmup = MetricWarmup, iterations = MetricIterations):
        texts.foreach(text => Bench.blackhole(TextMeasurer.openCv.measure(text, MetricFont, MetricScale)))
    val reused =
      Bench.measure("256 session-cached text metrics", warmup = MetricWarmup, iterations = MetricIterations):
        texts.foreach(text => Bench.blackhole(cache.measure(text, MetricFont, MetricScale)))
    results += uncached
    results += reused
    reportDelta(uncached, reused)
    println(s"Session retention: ${cache.entryCount} entries, ${cache.retainedChars} UTF-16 code units")
    cache.clear()
    require(cache.entryCount == 0 && cache.retainedChars == 0, "clear retained session text")
    Bench.report("Graphics batch layout and opt-in metric caching", results.result())
