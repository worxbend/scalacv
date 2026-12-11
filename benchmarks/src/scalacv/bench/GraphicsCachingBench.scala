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
      val pair: (Picture, Picture) => Picture = this match
        case Row => layout.beside(_, _)
        case Column => layout.above(_, _)
      items.foldLeft(Picture.empty)(pair)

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

  /** Text-metric measurements per timed call, cycling through [[DistinctLabels]] distinct labels. */
  private val MetricTextCount = 256
  private val DistinctLabels = 16

  /** Margin, in pixels, around a picture rendered for hashing. */
  private val Pad = 8

  private def pixelHash(layout: PictureLayout, picture: Picture): Long =
    val b = layout.bounds(picture).getOrElse(throw IllegalStateException("cannot hash an empty picture"))
    val canvasWidth = b.width.ceil.toInt + 2 * Pad + 1
    val canvasHeight = b.height.ceil.toInt + 2 * Pad + 1
    Using.resource(picture.translate(Pad - b.minX, Pad - b.minY).render(canvasWidth, canvasHeight)): image =>
      PixelHash.of(image.mat)

  private def reportDelta(baseline: Bench.Result, optimized: Bench.Result): Unit =
    val reduction = optimized.reductionPercentFrom(baseline)
    val separate = optimized.distinguishableFrom(baseline)
    println(f"${optimized.name}: reduction=$reduction%.1f%%, non-overlapping 95%% CIs=$separate")

  /** A layout workload: its label, its pictures, and whether it also times the session metric cache. */
  private final case class Scene(kind: String, items: Seq[Picture], measuresMetricCache: Boolean)

  /** Times fold versus batch layout for every scene and axis, after asserting equal bounds and pixels. */
  private def layoutResults(
      plain: PictureLayout,
      cached: PictureLayout,
      scenes: Seq[Scene]
  ): Vector[Bench.Result] =
    val perScene =
      for scene <- scenes.toVector; axis <- Axis.values.toVector
      yield
        verifyLayout(plain, cached, scene, axis)
        timeLayout(plain, cached, scene, axis)
    perScene.flatten

  /** Asserts fold, batch and cached batch layout agree on bounds and pixels, and prints the agreed values. */
  private def verifyLayout(plain: PictureLayout, cached: PictureLayout, scene: Scene, axis: Axis): Unit =
    val kind = scene.kind
    val items = scene.items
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

  /** [[Bench.measure]] with the layout warmup and iteration counts. */
  private def measureLayout(name: String)(body: => Unit): Bench.Result =
    Bench.measure(name, warmup = LayoutWarmup, iterations = LayoutIterations)(body)

  /** Times fold versus batch layout, and cached batch layout when the scene measures the metric cache. */
  private def timeLayout(
      plain: PictureLayout,
      cached: PictureLayout,
      scene: Scene,
      axis: Axis
  ): Seq[Bench.Result] =
    val kind = scene.kind
    val items = scene.items
    val label = axis.label
    val baseline = measureLayout(s"$kind $label fold + bounds"):
      Bench.blackhole(plain.bounds(axis.fold(plain, items)).hashCode)
    val batched = measureLayout(s"$kind $label batch + bounds"):
      Bench.blackhole(plain.bounds(axis.batch(plain, items)).hashCode)
    reportDelta(baseline, batched)
    val reused = Option.when(scene.measuresMetricCache):
      val result = measureLayout(s"$kind $label batch cached + bounds"):
        Bench.blackhole(cached.bounds(axis.batch(cached, items)).hashCode)
      reportDelta(batched, result)
      result
    Seq(baseline, batched) ++ reused

  /** Times uncached versus session-cached text metrics, after asserting the cache returns the same metrics,
    * then clears the cache and asserts it retained nothing.
    */
  private def metricResults(cache: TextMetricCache): Seq[Bench.Result] =
    val texts = (0 until MetricTextCount).map(i => s"session-label-${i % DistinctLabels}")
    cache.clear()
    texts.foreach { text =>
      val memoized = cache.measure(text, MetricFont, MetricScale)
      val direct = TextMeasurer.openCv.measure(text, MetricFont, MetricScale)
      require(memoized == direct, s"cached metrics for '$text' differ: $memoized != $direct")
    }
    val uncached =
      Bench.measure(
        s"$MetricTextCount uncached text metrics",
        warmup = MetricWarmup,
        iterations = MetricIterations
      ):
        texts.foreach(text => Bench.blackhole(TextMeasurer.openCv.measure(text, MetricFont, MetricScale)))
    val reused =
      Bench.measure(
        s"$MetricTextCount session-cached text metrics",
        warmup = MetricWarmup,
        iterations = MetricIterations
      ):
        texts.foreach(text => Bench.blackhole(cache.measure(text, MetricFont, MetricScale)))
    reportDelta(uncached, reused)
    println(s"Session retention: ${cache.entryCount} entries, ${cache.retainedChars} UTF-16 code units")
    cache.clear()
    require(cache.entryCount == 0 && cache.retainedChars == 0, "clear retained session text")
    Seq(uncached, reused)

  def main(args: Array[String]): Unit =
    OpenCv.load()
    val plain = new PictureLayout(TextMeasurer.openCv)
    val cache = new TextMetricCache(TextMeasurer.openCv, maxEntries = 64, maxChars = 1024)
    val cached = new PictureLayout(cache)
    val scenes = Seq(
      Scene(
        "shapes",
        (0 until 200).map(i => Picture.circle(Point(20, 20), 5 + i % 7).fillColor(Color.Green)),
        measuresMetricCache = false
      ),
      Scene(
        "text",
        (0 until 200).map(i => Picture.text(s"label-${i % DistinctLabels}", Point(20, 20)).fontScale(0.5)),
        measuresMetricCache = true
      )
    )
    val layout = layoutResults(plain, cached, scenes)
    val metrics = metricResults(cache)
    Bench.report("Graphics batch layout and opt-in metric caching", layout ++ metrics)
