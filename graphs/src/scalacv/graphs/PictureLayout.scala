package scalacv.graphs

import scalacv.*

/** Backend-controlled text measurement. The result includes the descender baseline, as in [[Draw.textSize]].
  * Measurement deliberately uses the historical one-pixel glyph metrics, independently of stroke width.
  *
  * An open trait that consumers may implement: within a minor line a new member added to it always carries a
  * default implementation, so an existing implementation keeps compiling.
  */
trait TextMeasurer:

  /** The size of `text` in `font` at `scale`, in pixels: `size.height` is the rise above the baseline and
    * `baseline` the descent below it. It must be deterministic: the same arguments give the same metrics, as
    * layout may measure one text more than once.
    */
  def measure(text: String, font: Font, scale: Double): TextMetrics

object TextMeasurer:
  /** The existing Hershey metrics. Native loading occurs only when text is actually measured. */
  def openCv: TextMeasurer = OpenCvRenderer.textMeasurer

/** Geometry and layout with explicitly chosen text metrics. Shape-only measurement never calls the measurer;
  * text remains axis-aligned at its transformed anchor. Bounds describe geometry, not ink.
  */
final class PictureLayout(val textMeasurer: TextMeasurer):

  /** The geometric bounds of `picture` after its transforms, or `None` when it draws nothing. Text is
    * measured through [[textMeasurer]].
    *
    * @throws IllegalArgumentException
    *   if a transform maps a coordinate, radius or text scale to a non-finite value, or a text scale is
    *   negative.
    */
  def bounds(picture: Picture): Option[Bounds] =
    PictureTraversal.foldLeft(picture)(Option.empty[Bounds])((acc, prim, style) =>
      union(acc, primBounds(prim, style))
    )

  /** Places `that` to the right of `first`, with centres aligned vertically.
    *
    * @throws IllegalArgumentException
    *   if measuring a picture fails as [[bounds]] does.
    */
  def beside(first: Picture, that: Picture, gap: Double = PictureLayout.DefaultGap): Picture =
    place(first, that, horizontalOffset(gap))

  /** Places `that` below `first`, with centres aligned horizontally.
    *
    * @throws IllegalArgumentException
    *   if measuring a picture fails as [[bounds]] does.
    */
  def above(first: Picture, that: Picture, gap: Double = PictureLayout.DefaultGap): Picture =
    place(first, that, verticalOffset(gap))

  /** Places `that` after `first` along the packing axis; an empty side contributes nothing. */
  private def place(first: Picture, that: Picture, offset: (Bounds, Bounds) => (Double, Double)): Picture =
    (bounds(first), bounds(that)) match
      case (Some(a), Some(b)) =>
        val (dx, dy) = offset(a, b)
        Picture.all(Seq(first, that.translate(dx, dy)))
      case (Some(_), None) => first
      case (None, _) => that

  /** Tight horizontal packing with the same alignment and painter's order as a left fold of [[beside]]. Each
    * input is measured at most twice, without rescanning the placed prefix. Empty inputs take no space; the
    * first non-empty input keeps its position. Metrics must remain stable during this call. No bounds are
    * retained after layout.
    *
    * @throws IllegalArgumentException
    *   if measuring a picture fails as [[bounds]] does.
    */
  def row(pictures: Seq[Picture], gap: Double = PictureLayout.DefaultGap): Picture =
    pack(pictures, horizontalOffset(gap))

  /** Tight vertical packing, like a left fold of [[above]], measuring each input at most twice without
    * rescanning the placed prefix. Empty inputs take no space; the first non-empty input keeps its position.
    * Metrics must remain stable during this call. No bounds are retained after layout.
    *
    * @throws IllegalArgumentException
    *   if measuring a picture fails as [[bounds]] does.
    */
  def column(pictures: Seq[Picture], gap: Double = PictureLayout.DefaultGap): Picture =
    pack(pictures, verticalOffset(gap))

  /** `PictureLayout.pack`'s fold state: the pictures placed so far and the union of their bounds. */
  private final case class Packing(placed: Vector[Picture], accumulated: Option[Bounds])

  private def pack(pictures: Seq[Picture], offset: (Bounds, Bounds) => (Double, Double)): Picture =
    val packed = pictures.foldLeft(Packing(Vector.empty, None)) { (state, picture) =>
      bounds(picture).fold(state) { b =>
        state.accumulated match
          case None => Packing(state.placed :+ picture, Some(b))
          case Some(a) =>
            val (dx, dy) = offset(a, b)
            val translated = picture.translate(dx, dy)
            // Measure in the actual transform context: translating an existing box changes floating-point
            // association (e.g. (center + dx) + radius versus (center + radius) + dx).
            Packing(state.placed :+ translated, union(Some(a), bounds(translated)))
      }
    }
    Picture.all(packed.placed)

  private def horizontalOffset(gap: Double)(a: Bounds, b: Bounds): (Double, Double) =
    (a.maxX + gap - b.minX, a.centerY - b.centerY)

  private def verticalOffset(gap: Double)(a: Bounds, b: Bounds): (Double, Double) =
    (a.centerX - b.centerX, a.maxY + gap - b.minY)

  /** Uniform cells based on the largest measured picture. Empty pictures retain their cell.
    *
    * @throws IllegalArgumentException
    *   if `columns` is below 1, or measuring a picture fails as [[bounds]] does.
    */
  def grid(pictures: Seq[Picture], columns: Int, gap: Double = PictureLayout.DefaultGap): Picture =
    require(columns >= 1, s"a grid needs at least one column, got $columns")
    val measured = pictures.map(bounds)
    val present = measured.flatten
    val cellW = present.map(_.width).maxOption.getOrElse(0.0) + gap
    val cellH = present.map(_.height).maxOption.getOrElse(0.0) + gap
    Picture.all(pictures.zip(measured).zipWithIndex.map { case ((p, measuredBounds), i) =>
      measuredBounds match
        case Some(b) => p.translate((i % columns) * cellW - b.minX, (i / columns) * cellH - b.minY)
        case None => p
    })

  /** A text label boxed using this backend's metrics, including descenders and padding.
    *
    * @throws IllegalArgumentException
    *   if `padding` is negative, `fontScale` is negative or not finite, `at` is non-finite or outside the
    *   `Int` range, or the box size overflows an `Int`.
    */
  def label(
      text: String,
      at: Point,
      textColor: Color = Color.White,
      background: Color = Color.Black,
      padding: Int = PictureLayout.DefaultLabelPadding,
      fontScale: Double = PictureStyle.DefaultFontScale,
      font: Font = PictureStyle.DefaultFont
  ): Picture =
    require(padding >= 0, s"label padding must be non-negative, got $padding")
    require(
      Rejected.isNonNegativeFinite(fontScale),
      s"label font scale must be finite and non-negative, got $fontScale"
    )
    require(
      at.isFinite && isWithinIntRange(at.x.round) && isWithinIntRange(at.y.round),
      s"label anchor `at` must be finite and within the Int range, got $at"
    )
    val m = textMeasurer.measure(text, font, fontScale)
    require(
      m.size.width <= Int.MaxValue && m.size.height <= Int.MaxValue,
      s"measured text size exceeds Int range, got ${m.size}"
    )
    val w = m.size.width.round + 2L * padding
    val h = m.size.height.round + m.baseline.toLong + 2L * padding
    require(
      w >= 0 && w <= Int.MaxValue && h >= 0 && h <= Int.MaxValue,
      s"label box size exceeds the Int range, got ${w}x$h"
    )
    val box = Rect(at.x.round.toInt, at.y.round.toInt, w.toInt, h.toInt)
    val baseline = Point(at.x + padding, at.y + padding + m.size.height)
    Picture
      .text(text, baseline)
      .strokeColor(textColor)
      .fontScale(fontScale)
      .font(font)
      .on(Picture.rectangle(box).fillColor(background).noStroke)

  private def isWithinIntRange(value: Long): Boolean = value >= Int.MinValue && value <= Int.MaxValue

  private def union(a: Option[Bounds], b: Option[Bounds]): Option[Bounds] = (a, b) match
    case (Some(x), Some(y)) => Some(x.union(y))
    case (some, None) => some
    case (None, some) => some

  /** Geometric extent: empty paths have no bounds; stroke and antialiasing padding belongs to the backend. */
  private def primBounds(prim: RenderPrimitive, style: PictureStyle): Option[Bounds] =
    import RenderPrimitive.*
    prim match
      case Circle(c, r) => extentOf(PictureLayout.circleCorners(c, r))
      case Path(points, _) => extentOf(points)
      case Text(txt, p) =>
        extentOf(PictureLayout.textCorners(p, textMeasurer.measure(txt, style.font, style.fontScale)))

  private def extentOf(points: Seq[Point]): Option[Bounds] =
    if points.isEmpty then None
    else
      Rejected.requireAll(points, "bounds must be finite")(_.isFinite)
      Some(PictureLayout.enclosing(points))

object PictureLayout:

  /** Pixels between neighbouring pictures in a packed or gridded layout. */
  private[graphs] val DefaultGap: Double = 8

  /** Pixels between a label's text and the edge of its background box. */
  private[graphs] val DefaultLabelPadding: Int = 4

  /** The smallest box enclosing every point, in one pass. `points` must not be empty. */
  private[graphs] def enclosing(points: Seq[Point]): Bounds =
    require(points.nonEmpty, "enclosing needs at least one point")
    val it = points.iterator
    val first = it.next()
    var minX = first.x
    var minY = first.y
    var maxX = first.x
    var maxY = first.y
    while it.hasNext do
      val p = it.next()
      minX = math.min(minX, p.x)
      minY = math.min(minY, p.y)
      maxX = math.max(maxX, p.x)
      maxY = math.max(maxY, p.y)
    Bounds(minX, minY, maxX, maxY)

  /** Convenience layout using the existing OpenCV metrics, only for text-bearing scenes. */
  val openCv: PictureLayout = new PictureLayout(TextMeasurer.openCv)

  /** The top-left and bottom-right corners of `m`'s text box. putText anchors on the baseline: glyphs rise
    * `size.height` above `anchor.y` and descend `baseline` below it.
    */
  private[graphs] def textCorners(anchor: Point, m: TextMetrics): Seq[Point] =
    Seq(Point(anchor.x, anchor.y - m.size.height), Point(anchor.x + m.size.width, anchor.y + m.baseline))

  /** The top-left and bottom-right corners of the square enclosing a circle of `radius` around `center`. */
  private[graphs] def circleCorners(center: Point, radius: Double): Seq[Point] =
    Seq(Point(center.x - radius, center.y - radius), Point(center.x + radius, center.y + radius))
