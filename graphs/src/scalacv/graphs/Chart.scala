package scalacv.graphs

import scalacv.*

/** Minimal data visualisation, built from [[Picture]] — proof that the graphics layer composes into charts,
  * and a handy way to overlay a plot on an image (a histogram beside a detection, a signal on a frame).
  *
  * Each returns a `Picture` sized to a `width`×`height` box with its origin at the top-left, so it composes
  * and transforms like any other picture: `Chart.bars(counts, 200, 80).at(Point(10, 10))` drops a chart into
  * a corner.
  */
object Chart:

  /** Pixels kept between the plot and the box edge so a stroke on the outermost value stays inside. */
  private val StrokeInset = 2

  /** Pie slices start at the top; OpenCV angles grow clockwise from 3 o'clock. */
  private val TwelveOClockDegrees = -90.0

  /** Degrees in a whole pie, shared out between the slices. */
  private val FullTurnDegrees = 360.0

  /** Pixels between histogram bars, so adjacent bins stay distinguishable. */
  private val HistogramBarGap = 1

  /** Fade factor applied to the shaded region under an area chart's line. */
  private val AreaFillFade = 0.7

  // Scale before subtraction when the finite endpoints span more than Double.MaxValue.
  private def fraction(v: Double, lo: Double, hi: Double): Double =
    val span = hi - lo
    if span.isFinite then (v - lo) / span
    else (v / 2 - lo / 2) / (hi / 2 - lo / 2)

  /** The drawing box every chart needs. A non-positive box yields degenerate `Rect`s and divide-by-span
    * artifacts rather than a picture, so it is a precondition violation — thrown, like the other graphics
    * value types validate their invariants — not a silently empty chart.
    */
  private def requireBox(width: Int, height: Int): Unit =
    require(width > 0 && height > 0, s"a chart needs a positive box, got ${width}x$height")

  private def requireFinite(values: Seq[Double]): Unit =
    Rejected.requireAll(values, "chart values must be finite")(_.isFinite)

  /** The largest magnitude, or 1 for an all-zero series so it divides safely. `values` must be non-empty. */
  private def peakMagnitude(values: Seq[Double]): Double =
    val peak = values.map(math.abs).max
    if peak > 0 then peak else 1.0

  /** Pixels a series may span: a 2px top inset keeps the tallest stroke inside the box, shrinking to leave at
    * least one pixel in tiny boxes.
    */
  private def plotHeight(height: Int): Int = height - math.min(StrokeInset, height - 1)

  /** A bottom-aligned bar chart of `values` (scaled to the tallest). Requested gaps shrink to fit; more bars
    * than horizontal pixels are rejected. Insets shrink to zero in one-pixel boxes, retaining at least one
    * pixel of plotting height. Bounds describe geometry, not stroke/antialiasing ink.
    *
    * **Magnitude semantics:** a value is plotted as `math.abs(v)` — `-5` draws the very bar `5` draws, rising
    * from the bottom edge. There is no zero line and no downward bar; if the sign of your data carries
    * meaning, split the series or re-base it yourself before charting.
    *
    * @throws IllegalArgumentException
    *   if the box is not positive on both sides, a value is not finite, `gap` is negative, or there are more
    *   bars than horizontal pixels.
    */
  def bars(values: Seq[Double], width: Int, height: Int, color: Color = Color.Blue, gap: Int = 4): Picture =
    requireBox(width, height)
    requireFinite(values)
    require(gap >= 0, s"bar gap must be non-negative, got $gap")
    require(
      values.sizeIs <= width,
      s"bar chart needs at least one pixel per bar, got ${values.size} bars in width $width"
    )
    if values.isEmpty then Picture.empty
    else
      val peak = peakMagnitude(values)
      val n = values.size
      // Reduce requested gaps before reducing bars; reject more bars than horizontal pixels.
      val spacing = math.min(gap.toLong, (width.toLong - n) / (n.toLong + 1)).toInt
      val barWidth = ((width.toLong - spacing.toLong * (n.toLong + 1)) / n).toInt
      Picture.all(values.zipWithIndex.map { (v, i) =>
        val h = (math.abs(v) / peak * plotHeight(height)).round.toInt
        val x = spacing + i * (barWidth + spacing)
        Picture.rectangle(Rect(x, height - h, barWidth, h)).fillColor(color).noStroke
      })

  /** The polyline every series chart is drawn from: `values` spread evenly across the width, their magnitudes
    * scaled against the largest one so the tallest point sits at the top of the box (the 2px inset keeps that
    * point's stroke inside the box rather than clipped by its edge).
    *
    * [[line]] and [[area]] must agree on this shape down to the pixel — `area` strokes the very same polyline
    * on top of its own fill — so they share one definition. Were each to derive it, a later change to the
    * scaling on one side would let a fill drift away from its own outline, with nothing to catch it.
    *
    * Only [[series]] calls this, after its `values.sizeIs < 2` guard: the `values.size - 1` divisor is zero
    * below two points.
    */
  private def seriesPoints(values: Seq[Double], width: Int, height: Int): Seq[Point] =
    val peak = peakMagnitude(values)
    val last = values.size - 1
    val plot = plotHeight(height)
    values.zipWithIndex.map { (v, i) =>
      Point(i.toDouble / last * width, height - math.abs(v) / peak * plot)
    }

  /** The validation and empty-series handling [[line]] and [[area]] share; `draw` gets [[seriesPoints]]. */
  private def series(values: Seq[Double], width: Int, height: Int)(draw: Seq[Point] => Picture): Picture =
    requireBox(width, height)
    requireFinite(values)
    if values.sizeIs < 2 then Picture.empty
    else draw(seriesPoints(values, width, height))

  /** A line chart of `values` across the width (scaled to the largest magnitude).
    *
    * **Magnitude semantics:** points sit at `math.abs(v)` — a signed series traces the same polyline as its
    * absolute values, measured up from the bottom edge. The sign is not plotted; chart a re-based series if
    * you need it.
    *
    * @throws IllegalArgumentException
    *   if the box is not positive on both sides, or a value is not finite.
    */
  def line(
      values: Seq[Double],
      width: Int,
      height: Int,
      color: Color = Color.Green,
      strokeWidth: Int = 2
  ): Picture =
    series(values, width, height)(points =>
      Picture.polyline(points).strokeColor(color).strokeWidth(strokeWidth)
    )

  /** A scatter plot of `(x, y)` data, its range mapped into the box. Marker radii shrink to half the shorter
    * dimension when necessary to keep geometry inside the box.
    *
    * @throws IllegalArgumentException
    *   if the box is not positive on both sides, `radius` is negative or not finite, or a coordinate is not
    *   finite.
    */
  def scatter(
      points: Seq[(Double, Double)],
      width: Int,
      height: Int,
      color: Color = Color.Red,
      radius: Double = 3
  ): Picture =
    requireBox(width, height)
    Rejected.requireRadius(radius)
    Rejected.requireAll(points, "scatter values must be finite")((x, y) => x.isFinite && y.isFinite)
    if points.isEmpty then Picture.empty
    else
      val r = math.min(radius, math.min(width, height) / 2.0)
      val xs = points.map(_._1)
      val ys = points.map(_._2)
      val (minX, maxX) = (xs.min, xs.max)
      val (minY, maxY) = (ys.min, ys.max)
      def axis(v: Double, lo: Double, hi: Double, extent: Int): Double =
        if hi == lo then extent / 2.0 else fraction(v, lo, hi) * (extent - 2 * r) + r
      def sx(x: Double): Double = axis(x, minX, maxX, width)
      def sy(y: Double): Double = height - axis(y, minY, maxY, height)
      Picture.all(points.map((x, y) => Picture.marker(Point(sx(x), sy(y)), color, r)))

  /** A filled area chart of `values` across the width — a [[line]] closed down to the baseline. Shares
    * [[line]]'s **magnitude semantics**: negative values fill as their absolute values, up from the baseline.
    *
    * @throws IllegalArgumentException
    *   if the box is not positive on both sides, or a value is not finite.
    */
  def area(
      values: Seq[Double],
      width: Int,
      height: Int,
      color: Color = Color.Blue,
      strokeWidth: Int = 2
  ): Picture =
    series(values, width, height): top =>
      val filled = (Point(0, height.toDouble) +: top) :+ Point(width.toDouble, height.toDouble)
      Picture
        .polyline(top)
        .strokeColor(color)
        .strokeWidth(strokeWidth)
        .under(Picture.polygon(filled).fillColor(color.fadeOut(AreaFillFade)).noStroke)

  /** A pie chart of `values` (their proportions), coloured from `palette` and cycling it if short.
    *
    * **Magnitude semantics:** each slice's share is `math.abs(v)` over the summed magnitudes — a negative
    * value buys the same wedge as its absolute value, never a negative or missing slice.
    *
    * An empty `palette`, an empty `values`, or values whose magnitudes are all zero draws nothing and returns
    * `Picture.empty`; it does not throw. The box and finiteness checks below still run first.
    *
    * @throws IllegalArgumentException
    *   if the box is not positive on both sides, or a value is not finite.
    */
  def pie(
      values: Seq[Double],
      width: Int,
      height: Int,
      palette: Seq[Color] = Color.categorical
  ): Picture =
    requireBox(width, height)
    requireFinite(values)
    val peak = values.map(math.abs).maxOption.getOrElse(0.0)
    val positive = values.map(v => if peak == 0 then 0.0 else math.abs(v) / peak)
    val total = positive.sum
    if total <= 0 || palette.isEmpty then Picture.empty
    else
      val center = Point(width / 2.0, height / 2.0)
      val radius = math.max(0.0, math.min(width, height) / 2.0 - StrokeInset)
      // Each slice's start angle is the running total of the ones before it, so `scanLeft` states it
      // directly, with no side effect: it stays correct for any `Seq`, including a lazy or re-traversed one.
      val sweeps = positive.map(_ / total * FullTurnDegrees)
      val starts = sweeps.scanLeft(TwelveOClockDegrees)(_ + _)
      val colors = palette.toIndexedSeq
      // A zero-value slice keeps its palette index but draws nothing: a zero-sweep sector would still paint
      // a spoke from the centre to the rim in its colour.
      Picture.all(sweeps.zip(starts).zipWithIndex.collect {
        case ((sweep, start), i) if sweep > 0 =>
          Picture
            .sector(center, radius, radius, start, start + sweep)
            .fillColor(colors(i % colors.size))
            .noStroke
      })

  /** A histogram: bins `data` into `bins` equal-width buckets across its range, then draws the counts as
    * [[bars]]. The one call for "what does this distribution look like".
    *
    * @throws IllegalArgumentException
    *   if the box is not positive on both sides, `bins` is below 1 or above `width`, or a datum is not
    *   finite.
    */
  def histogram(
      data: Seq[Double],
      bins: Int,
      width: Int,
      height: Int,
      color: Color = Color.Purple
  ): Picture =
    require(bins >= 1, s"a histogram needs at least one bin, got $bins")
    requireBox(width, height)
    require(bins <= width, s"histogram needs at least one pixel per bin, got $bins bins in width $width")
    Rejected.requireAll(data, "histogram data must be finite")(_.isFinite)
    if data.isEmpty then Picture.empty
    else
      val lo = data.min
      val hi = data.max
      val counts = Array.fill(bins)(0.0)
      data.foreach { v =>
        val idx = if hi == lo then 0 else math.min(bins - 1, (fraction(v, lo, hi) * bins).toInt)
        counts(idx) += 1
      }
      bars(counts.toSeq, width, height, color, gap = HistogramBarGap)
