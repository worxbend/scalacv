package scalacv.graphs

import scala.annotation.tailrec

import org.opencv.core.{Core, Mat, Scalar as CvScalar}
import org.opencv.imgproc.Imgproc

import scalacv.*

/** The OpenCV image backend. Rendering consumes the input Image exactly as `image.draw` does; the returned
  * Image is owned by the caller. Shape construction and geometry need no native loading.
  */
object OpenCvRenderer:

  /** OpenCV's Hershey text metrics. Native loading happens on the first measurement, not here. */
  val textMeasurer: TextMeasurer = new TextMeasurer:
    def measure(text: String, font: Font, scale: Double): TextMetrics = Draw.textSize(text, font, scale)

  /** Layout with [[textMeasurer]]: the same instance as [[PictureLayout.openCv]]. */
  def layout: PictureLayout = PictureLayout.openCv

  /** Consumes `image` and returns the annotated image, including for an empty picture. The input image is
    * released on failure too.
    *
    * @throws IllegalArgumentException
    *   if a transform maps a coordinate, radius or text scale to a non-finite value, a text scale is
    *   negative, or the geometry exceeds the raster range or floating-point resolution.
    * @throws CvError.NativeCall
    *   if a native draw fails.
    */
  def renderOn(picture: Picture, image: Image): Image = image.paint(mat => Graphics.renderTo(picture, mat))

  /** Renders onto a fresh BGR canvas owned by the caller.
    *
    * @throws IllegalArgumentException
    *   if width or height is not positive, or as [[renderOn]] does.
    * @throws CvError.NativeCall
    *   if allocating the canvas or a native draw fails.
    */
  def render(picture: Picture, width: Int, height: Int, background: Color = Color.Black): Image =
    renderOn(picture, Image.blank(width, height, background.toBgrScalar))

/** Native raster operations and ROI blending, isolated from scene data and geometric layout. */
private[graphs] object Graphics:

  /** Draws `picture` onto `mat`. Native failures become [[CvError.NativeCall]]; geometry `require` failures
    * stay `IllegalArgumentException`.
    */
  def renderTo(picture: Picture, mat: Mat): Unit =
    Cv.orThrow("draw picture")(new OpenCvDrawing(mat).render(picture))

  /** The [[Renderer]] bound to `mat`: dispatches primitives to [[drawPrim]]. */
  private final class OpenCvDrawing(mat: Mat) extends Renderer:
    def textMeasurer: TextMeasurer = TextMeasurer.openCv
    protected def draw(primitive: RenderPrimitive, style: PictureStyle): Unit =
      drawPrim(primitive, mat, style)

  private def drawPrim(prim: RenderPrimitive, mat: Mat, style: PictureStyle): Unit =
    import RenderPrimitive.*
    prim match
      case Circle(c, radius) => drawCircle(mat, c, radius, style)
      case Path(pts, closed) =>
        if closed then style.fill.foreach(col => fillPoly(mat, pts, col, style))
        style.strokeColor.foreach(col => strokePath(mat, pts, closed, col, style))
      case Text(txt, p) => drawText(mat, txt, p, style)

  private def drawCircle(mat: Mat, c: Point, radius: Double, style: PictureStyle): Unit =
    require(radius <= Int.MaxValue, s"circle radius exceeds raster range, got $radius")
    require(Preconditions.inRasterRange(c), s"circle centre exceeds raster range, got $c")
    val r = radius.round.toInt
    lazy val roi = roiOf(mat, PictureLayout.circleCorners(c, r.toDouble), style.strokeWidth)
    style.fill.foreach(col =>
      alpha(mat, col, roi)(m => Imgproc.circle(m, c.toCv, r, cvColor(col), Imgproc.FILLED, lineType(style)))
    )
    style.strokeColor.foreach: col =>
      style.dash match
        case None =>
          alpha(mat, col, roi)(m =>
            Imgproc.circle(m, c.toCv, r, cvColor(col), style.strokeWidth, lineType(style))
          )
        case Some(_) => strokePath(mat, circlePolygon(c, r), closed = true, col, style)

  private def drawText(mat: Mat, txt: String, p: Point, style: PictureStyle): Unit =
    require(Preconditions.inRasterRange(p), s"text anchor exceeds raster range, got $p")
    style.strokeColor.foreach: col =>
      val scale = style.fontScale
      // Only a translucent colour needs the ROI, so an opaque label is never measured.
      lazy val roi =
        roiOf(
          mat,
          PictureLayout.textCorners(p, TextMeasurer.openCv.measure(txt, style.font, scale)),
          style.strokeWidth
        )
      alpha(mat, col, roi): dst =>
        Imgproc.putText(
          dst,
          txt,
          p.toCv,
          style.font.cvValue,
          scale,
          cvColor(col),
          style.strokeWidth,
          lineType(style)
        )

  /** A pixel-space bounding box that conservatively contains every pixel a draw of `points` with the given
    * stroke width can touch, clipped to the image; [[inkMargin]] sets how far beyond the geometry that
    * reaches. Over-covering only costs a little speed, under-covering would clip. An empty result (no points,
    * or fully off-canvas) tells [[alpha]] there is nothing to blend.
    */
  private def roiOf(mat: Mat, points: Seq[Point], strokeWidth: Int): Rect =
    if points.isEmpty then Rect(0, 0, 0, 0)
    else
      val margin = inkMargin(strokeWidth)
      val box = PictureLayout.enclosing(points)
      def clampTo(limit: Int)(v: Double): Int = math.max(0, math.min(limit, v.toInt))
      val x0 = clampTo(mat.cols)(math.floor(box.minX - margin))
      val y0 = clampTo(mat.rows)(math.floor(box.minY - margin))
      val x1 = clampTo(mat.cols)(math.ceil(box.maxX + margin))
      val y1 = clampTo(mat.rows)(math.ceil(box.maxY + margin))
      Rect(x0, y0, x1 - x0, y1 - y0)

  private def fillPoly(mat: Mat, points: Seq[Point], col: Color, style: PictureStyle): Unit =
    Rejected.requireAll(points, "polygon vertex exceeds raster range")(Preconditions.inRasterRange)
    if points.sizeIs >= 3 then
      alpha(mat, col, roiOf(mat, points, style.strokeWidth)): m =>
        DrawOps.withPolygons(Seq(points))(polys => Imgproc.fillPoly(m, polys, cvColor(col), lineType(style)))

  private def strokePath(
      mat: Mat,
      points: Seq[Point],
      closed: Boolean,
      col: Color,
      style: PictureStyle
  ): Unit =
    if points.sizeIs >= 2 then
      val color = cvColor(col)
      val lt = lineType(style)
      alpha(mat, col, roiOf(mat, points, style.strokeWidth)): m =>
        style.dash match
          case None => strokeSolid(m, points, closed, color, style.strokeWidth, lt)
          case Some(dash) => strokeDashed(m, points, closed, Stroke(color, style.strokeWidth, lt, dash))

  private def strokeSolid(
      target: Mat,
      points: Seq[Point],
      closed: Boolean,
      color: CvScalar,
      strokeWidth: Int,
      lineType: Int
  ): Unit =
    val it = points.iterator
    val first = it.next()
    var prev = first
    while it.hasNext do
      val next = it.next()
      solidSegment(target, prev, next, color, strokeWidth, lineType)
      prev = next
    if closed then solidSegment(target, prev, first, color, strokeWidth, lineType)

  private def strokeDashed(target: Mat, points: Seq[Point], closed: Boolean, stroke: Stroke): Unit =
    val it = points.iterator
    val first = it.next()
    var prev = first
    var phase = 0.0
    while it.hasNext do
      val next = it.next()
      phase = dashSegment(target, prev, next, stroke, phase)
      prev = next
    if closed then
      val _ = dashSegment(target, prev, first, stroke, phase)

  /** Draws the part of a solid segment native code may draw: unchanged when both ends are in raster range,
    * else clipped to the canvas plus ink margin.
    */
  private def solidSegment(
      target: Mat,
      from: Point,
      to: Point,
      color: CvScalar,
      strokeWidth: Int,
      lineType: Int
  ): Unit =
    if Preconditions.inRasterRange(from) && Preconditions.inRasterRange(to) then
      Imgproc.line(target, from.toCv, to.toCv, color, strokeWidth, lineType)
    else
      val (delta, length) = displacement(from, to)
      require(length.isFinite, s"segment length exceeds raster range, got $length")
      if length != 0 then
        drawClippedSegment(target, from, unitOf(delta, length), length, color, strokeWidth, lineType)

  /** Draws the sub-segment of the ray `from + t * unit`, `t` in `[0, length]`, that lies within the canvas
    * plus ink margin, when non-empty.
    */
  private def drawClippedSegment(
      target: Mat,
      from: Point,
      unit: Point,
      length: Double,
      color: CvScalar,
      strokeWidth: Int,
      lineType: Int
  ): Unit =
    val (start, end) = clipChecked(target, from, unit, length, inkMargin(strokeWidth), "segment")
    if end > start then
      val clippedFrom = along(from, unit, start)
      val clippedTo = along(from, unit, end)
      require(
        Preconditions.inRasterRange(clippedFrom) && Preconditions.inRasterRange(clippedTo),
        s"clipped segment exceeds raster range, got $clippedFrom to $clippedTo"
      )
      Imgproc.line(target, clippedFrom.toCv, clippedTo.toCv, color, strokeWidth, lineType)

  /** Clip work to the canvas, but advance phase over the entire (even invisible) edge. */
  private def dashSegment(target: Mat, from: Point, to: Point, stroke: Stroke, phase: Double): Double =
    val (delta, length) = displacement(from, to)
    require(length.isFinite, s"dash segment length must be finite, got $length")
    val period = stroke.period
    if length > 0 then
      val unit = unitOf(delta, length)
      val margin = inkMargin(stroke.width)
      val (start, end) = clipChecked(target, from, unit, length, margin, "dash")
      if end > start then
        val anchor = along(from, unit, start)
        val visible = end - start
        // A widened interval must not schedule unbounded work either.
        val maxVisible = math.hypot(target.cols.toDouble + 2 * margin, target.rows.toDouble + 2 * margin)
        require(
          visible <= maxVisible * VisibleLengthSlack,
          s"dash clipping exceeds floating-point resolution, got visible length $visible"
        )
        val endPoint = along(anchor, unit, visible)
        require(
          Preconditions.inRasterRange(anchor) && Preconditions.inRasterRange(endPoint),
          s"dash clipping exceeds raster range, got $anchor to $endPoint"
        )
        emitDashes(target, anchor, unit, visible, (phase + start % period) % period, stroke)
    (phase + length % period) % period

  private def clipChecked(
      mat: Mat,
      from: Point,
      unit: Point,
      length: Double,
      margin: Double,
      kind: String
  ): (Double, Double) =
    val (start, end) = clipInterval(mat, from, unit, length, margin)
    // Check even a collapsed interval: at astronomical distances both clip boundaries can round
    // to the same Double, silently hiding an intersecting edge. Require quarter-pixel distance
    // resolution for potentially visible edges, in either direction; proven offscreen edges still
    // skip raster work and advance phase.
    if end >= start then
      require(
        math.ulp(length) <= MinDashResolution,
        s"$kind clipping exceeds floating-point resolution, got length $length"
      )
    (start, end)

  private def clipInterval(
      mat: Mat,
      from: Point,
      direction: Point,
      length: Double,
      margin: Double
  ): (Double, Double) =
    val xClipped = clipAxis((0.0, length), from.x, direction.x, -margin, mat.cols.toDouble + margin)
    clipAxis(xClipped, from.y, direction.y, -margin, mat.rows.toDouble + margin)

  /** Runs `paint` with `color`'s transparency. An opaque colour draws straight to `mat` and never evaluates
    * `roi`. A translucent one paints the shape opaquely onto `mat`, then blends `roi` back toward the pixels
    * it covered: `covered·t + original·(1-t)` per pixel, with `t = color.alpha / 255`.
    *
    * `roi` must contain every pixel `paint` can touch (see [[roiOf]]); pixels outside it are neither painted
    * nor blended, so the result equals blending the whole image.
    */
  private def alpha(mat: Mat, color: Color, roi: => Rect)(paint: Mat => Unit): Unit =
    if color.opaque then paint(mat)
    else blendWithin(mat, Color.toUnit(color.alpha), roi)(paint)

  /** The translucent half of [[alpha]]: `region` is evaluated once, by the caller, only when blending. */
  private def blendWithin(mat: Mat, t: Double, region: Rect)(paint: Mat => Unit): Unit =
    // A region clipped entirely off-canvas has nothing visible to blend.
    if region.width > 0 && region.height > 0 then
      Managed.use(mat.submat(region.toCv)): view =>
        // `backup` holds the original pixels of the ROI; `paint` then draws the shape opaquely onto `mat`
        // (through `view`'s shared data), and addWeighted blends the painted ROI back toward the backup.
        Managed.use(view.clone()): backup =>
          paint(mat)
          Core.addWeighted(view, t, backup, 1 - t, 0, view)

  /** OpenCV BGR scalar for `col`; alpha is applied by [[alpha]], not here. */
  private def cvColor(col: Color): CvScalar = col.toBgrScalar.toCv

  /** Pixels beyond the geometry a stroke can reach: its half-width, round caps/joins and antialiasing spread.
    */
  private def inkMargin(strokeWidth: Int): Double = strokeWidth + 3.0

  /** The vector from `from` to `to` and its Euclidean length. */
  private def displacement(from: Point, to: Point): (Point, Double) =
    val delta = Point(to.x - from.x, to.y - from.y)
    (delta, math.hypot(delta.x, delta.y))

  /** `delta` scaled to unit length; `length` must be its positive, finite length. */
  private def unitOf(delta: Point, length: Double): Point = Point(delta.x / length, delta.y / length)

  /** The point `t` units from `origin` along the unit vector `unit`. */
  private def along(origin: Point, unit: Point, t: Double): Point =
    Point(origin.x + unit.x * t, origin.y + unit.y * t)

  /** The resolved, native-ready parameters of one dashed stroke. */
  private final case class Stroke(color: CvScalar, width: Int, lineType: Int, dash: Dash):
    def period: Double = dash.on.toDouble + dash.off.toDouble

  /** Coarsest distance step, in pixels, at which a potentially visible dash edge is still clipped reliably.
    */
  private inline val MinDashResolution = 0.25

  /** Tolerance on the canvas diagonal for floating-point growth of a clipped dash interval. */
  private inline val VisibleLengthSlack = 1.01

  /** Draws the "on" runs of `stroke`'s dash along `visible` pixels from `anchor` in unit `direction`,
    * starting `startPhase` into the dash period.
    */
  private def emitDashes(
      mat: Mat,
      anchor: Point,
      direction: Point,
      visible: Double,
      startPhase: Double,
      stroke: Stroke
  ): Unit =
    val dash = stroke.dash
    val period = stroke.period
    def at(distance: Double): Point = along(anchor, direction, distance)
    @tailrec def loop(pos: Double, phase: Double): Unit =
      if pos < visible then
        val on = phase < dash.on
        val remaining = if on then dash.on - phase else period - phase
        val next = math.min(visible, pos + remaining)
        require(next > pos, s"dash geometry exceeds floating-point resolution, got position $pos")
        if on then Imgproc.line(mat, at(pos).toCv, at(next).toCv, stroke.color, stroke.width, stroke.lineType)
        loop(next, if on then dash.on.toDouble else 0.0)
    loop(0.0, startPhase)

  /** Narrows the ray-parameter `interval` to where `origin + t * direction` lies in `[low, high]` on one
    * axis; a parallel ray outside the slab yields an empty interval (end `-1`).
    */
  private def clipAxis(
      interval: (Double, Double),
      origin: Double,
      direction: Double,
      low: Double,
      high: Double
  ): (Double, Double) =
    val (start, end) = interval
    if direction == 0 then if origin < low || origin > high then (start, -1.0) else interval
    else
      val a = (low - origin) / direction
      val b = (high - origin) / direction
      (math.max(start, math.min(a, b)), math.min(end, math.max(a, b)))

  /** Vertices of the polygon a dashed circle is stroked along. */
  private inline val DashedCircleSegments = 48

  private def circlePolygon(center: Point, radius: Int): Seq[Point] =
    (0 until DashedCircleSegments).map(i =>
      Picture.polar(center, radius, 2 * math.Pi * i / DashedCircleSegments)
    )

  private def lineType(style: PictureStyle): Int =
    (if style.antialias then LineType.AntiAliased else LineType.Connected8).cvValue

/** The graphics extension on [[Image]]. `import scalacv.graphs.*` gives `image.draw(picture)` without making
  * the core image type depend on scene data or the graphics backend.
  */
extension (img: Image)

  /** Draws a composable [[Picture]] onto the image — the high-level graphics layer (shapes, dashed strokes,
    * text, transforms, transparency). Consumes this image and returns the annotated one; this image is
    * released on failure too.
    *
    * @throws IllegalArgumentException
    *   if a transform maps a coordinate, radius or text scale to a non-finite value, a text scale is
    *   negative, or the geometry exceeds the raster range or floating-point resolution.
    * @throws CvError.NativeCall
    *   if a native draw fails.
    */
  def draw(picture: Picture): Image = OpenCvRenderer.renderOn(picture, img)
