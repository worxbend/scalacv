package scalacv.graphs

import scalacv.*

/** The resolved style a renderer receives. Stroke widths remain in pixels under scene transforms; only circle
  * radii and text scales scale with the geometry.
  *
  * @param strokeColor
  *   the outline colour, and the colour text is painted in; `None` draws no outline and no text.
  * @param strokeWidth
  *   the outline width in pixels, at least 1 when set through [[Picture.strokeWidth]].
  * @param dash
  *   the outline dash pattern; `None` strokes solid.
  * @param fill
  *   the fill colour for circles and closed paths; `None` leaves them unfilled. Text ignores it.
  * @param font
  *   the Hershey font text is drawn in.
  * @param fontScale
  *   the text scale; in a style handed to [[Renderer]] it already includes the scene transform's scale.
  * @param antialias
  *   true for antialiased edges.
  */
final case class PictureStyle(
    strokeColor: Option[Color] = Some(Color.White),
    strokeWidth: Int = 1,
    dash: Option[Dash] = None,
    fill: Option[Color] = None,
    font: Font = PictureStyle.DefaultFont,
    fontScale: Double = PictureStyle.DefaultFontScale,
    antialias: Boolean = true
)

object PictureStyle:

  /** The text scale a picture uses until one is set: small, legible annotation text. */
  private[graphs] val DefaultFontScale: Double = 0.5

  /** The Hershey font a picture uses until one is set. */
  private[graphs] val DefaultFont: Font = Font.Simplex

/** Immutable contextual overrides. None inherits; Some(None) explicitly clears an optional property. */
private[graphs] final case class StylePatch(
    strokeColor: Option[Option[Color]] = None,
    strokeWidth: Option[Int] = None,
    dash: Option[Option[Dash]] = None,
    fill: Option[Option[Color]] = None,
    font: Option[Font] = None,
    fontScale: Option[Double] = None,
    antialias: Option[Boolean] = None
):
  def apply(style: PictureStyle): PictureStyle = PictureStyle(
    strokeColor.getOrElse(style.strokeColor),
    strokeWidth.getOrElse(style.strokeWidth),
    dash.getOrElse(style.dash),
    fill.getOrElse(style.fill),
    font.getOrElse(style.font),
    fontScale.getOrElse(style.fontScale),
    antialias.getOrElse(style.antialias)
  )

/** A stroke dash pattern — alternating on/off run lengths in pixels. OpenCV has no dashed line, so
  * [[Picture]] draws them by hand from this.
  *
  * @throws IllegalArgumentException
  *   if `on` or `off` is not positive.
  */
final case class Dash(on: Int, off: Int):
  require(on > 0 && off > 0, s"dash lengths must be positive, got on=$on off=$off")

object Dash:

  /** 10 pixels on, 8 off — a plain dashed line. */
  val dashed: Dash = Dash(10, 8)

  /** 1 pixel on, 6 off — a dotted line. */
  val dotted: Dash = Dash(1, 6)

  /** 4 pixels on, 4 off — short, tight dashes. */
  val dense: Dash = Dash(4, 4)

/** A 2×3 affine, mapping `(x, y)` → `(a·x + b·y + c, d·x + e·y + f)`. */
private[graphs] final case class Affine(a: Double, b: Double, c: Double, d: Double, e: Double, f: Double):
  def apply(p: Point): Point =
    val result = Point(a * p.x + b * p.y + c, d * p.x + e * p.y + f)
    require(result.isFinite, s"transformed coordinates must be finite, got $result")
    result

  /** This transform applied after `inner`: `p ↦ this(inner(p))`. */
  def compose(inner: Affine): Affine =
    Affine(
      a * inner.a + b * inner.d,
      a * inner.b + b * inner.e,
      a * inner.c + b * inner.f + c,
      d * inner.a + e * inner.d,
      d * inner.b + e * inner.e,
      d * inner.c + e * inner.f + f
    )

  /** The uniform scale this transform applies — used to scale circle radii and text. */
  def scaleFactor: Double =
    val result = math.hypot(a, d)
    require(result.isFinite, s"transform scale must be finite, got $result")
    result

private[graphs] object Affine:
  val identity: Affine = Affine(1, 0, 0, 0, 1, 0)
  def translate(dx: Double, dy: Double): Affine = Affine(1, 0, dx, 0, 1, dy)
  def scale(s: Double, about: Point): Affine =
    translate(about.x, about.y).compose(Affine(s, 0, 0, 0, s, 0)).compose(translate(-about.x, -about.y))
  def rotate(degrees: Double, about: Point): Affine =
    val r = math.toRadians(degrees)
    val rot = Affine(math.cos(r), -math.sin(r), 0, math.sin(r), math.cos(r), 0)
    translate(about.x, about.y).compose(rot).compose(translate(-about.x, -about.y))

/** The axis-aligned bounding box of a [[Picture]] — what the layout combinators ([[Picture.beside]],
  * [[Picture.above]]) measure to place pictures next to each other.
  */
final case class Bounds(minX: Double, minY: Double, maxX: Double, maxY: Double):

  /** The horizontal extent, `maxX - minX`. */
  def width: Double = maxX - minX

  /** The vertical extent, `maxY - minY`. */
  def height: Double = maxY - minY

  /** The x coordinate of the centre. */
  def centerX: Double =
    val sum = minX + maxX
    if sum.isFinite then sum / 2 else minX / 2 + maxX / 2

  /** The y coordinate of the centre. */
  def centerY: Double =
    val sum = minY + maxY
    if sum.isFinite then sum / 2 else minY / 2 + maxY / 2

  /** The smallest box enclosing both this and `other`. */
  def union(other: Bounds): Bounds =
    Bounds(
      math.min(minX, other.minX),
      math.min(minY, other.minY),
      math.max(maxX, other.maxX),
      math.max(maxY, other.maxY)
    )

/** An immutable, composable 2D drawing — the graphics layer, inspired by Doodle and adapted to image space.
  *
  * A `Picture` is a *value*: build primitives, style them, compose them, and only then render onto an image.
  * Because it composes, the same vocabulary annotates a detection, draws a chart, or makes generative art.
  *
  * {{{
  * import scalacv.*
  * import scalacv.graphs.*
  * OpenCv.load()
  *
  * // A dashed green box with a label — an overlay for a detected face:
  * val overlay =
  *   Picture.rectangle(face.box).strokeColor(Color.Green).strokeWidth(2).dashed
  *     .on(Picture.text("face", Point(face.box.x, face.box.y - 6)).strokeColor(Color.Green))
  *
  * image.draw(overlay) // draw it on
  * }}}
  *
  * Coordinates are image pixels (origin top-left, y down). Styling is contextual: a style set on a group is
  * the default its members inherit unless they set their own. Alpha in a [[Color]] gives real transparency
  * when drawn over an image.
  */
sealed trait Picture:

  /** This picture drawn on top of `under`. */
  def on(under: Picture): Picture = Picture.Over(this, under)

  /** This picture drawn underneath `over`. */
  def under(over: Picture): Picture = Picture.Over(over, this)

  /** The geometric bounds, or `None` for an empty scene. Shape-only measurement needs no native loading. Text
    * uses OpenCV metrics; choose [[Renderer.layout]] or [[PictureLayout]] for another backend.
    *
    * @throws IllegalArgumentException
    *   if a transform maps a coordinate, radius or text scale to a non-finite value, or a text scale is
    *   negative.
    */
  def bounds: Option[Bounds] = PictureLayout.openCv.bounds(this)

  /** Places `that` immediately to the right of this picture (centres aligned vertically), leaving `gap`
    * pixels between their bounding boxes. The Doodle-style horizontal layout.
    *
    * @throws IllegalArgumentException
    *   if measuring a picture fails as [[bounds]] does.
    */
  def beside(that: Picture, gap: Double = PictureLayout.DefaultGap): Picture =
    PictureLayout.openCv.beside(this, that, gap)

  /** Places `that` immediately below this picture (centres aligned horizontally), leaving `gap` pixels
    * between their bounding boxes. The Doodle-style vertical layout.
    *
    * @throws IllegalArgumentException
    *   if measuring a picture fails as [[bounds]] does.
    */
  def above(that: Picture, gap: Double = PictureLayout.DefaultGap): Picture =
    PictureLayout.openCv.above(this, that, gap)

  /** Translates by `(dx, dy)` pixels. */
  def translate(dx: Double, dy: Double): Picture = Picture.Transformed(this, Affine.translate(dx, dy))

  /** Translates so the picture's origin lands on `point`. */
  def at(point: Point): Picture = translate(point.x, point.y)

  /** Rotates `degrees` (clockwise, since y is down) about `about`. */
  def rotate(degrees: Double, about: Point = Point(0, 0)): Picture =
    Picture.Transformed(this, Affine.rotate(degrees, about))

  /** Scales by `factor` about `about`. */
  def scale(factor: Double, about: Point = Point(0, 0)): Picture =
    Picture.Transformed(this, Affine.scale(factor, about))

  /** Sets the outline colour (a group default its members may override). */
  def strokeColor(color: Color): Picture = styled(StylePatch(strokeColor = Some(Some(color))))

  /** Sets the outline width in pixels. Values below 1 are clamped to 1, as in [[stroke]]. */
  def strokeWidth(width: Int): Picture = styled(StylePatch(strokeWidth = Some(clampWidth(width))))

  /** Sets the outline colour and width together; a width below 1 is clamped to 1. */
  def stroke(color: Color, width: Int = 1): Picture =
    styled(StylePatch(strokeColor = Some(Some(color)), strokeWidth = Some(clampWidth(width))))

  /** Draws no outline. Text is painted with the stroke colour, so this also hides text. */
  def noStroke: Picture = styled(StylePatch(strokeColor = Some(None)))

  /** Sets the fill colour (for closed shapes). */
  def fillColor(color: Color): Picture = styled(StylePatch(fill = Some(Some(color))))

  /** Leaves closed shapes unfilled. */
  def noFill: Picture = styled(StylePatch(fill = Some(None)))

  /** Makes the outline dashed/dotted — the thing OpenCV cannot do on its own. */
  def strokeDash(dash: Dash): Picture = styled(StylePatch(dash = Some(Some(dash))))

  /** Dashes the outline with [[Dash.dashed]]. */
  def dashed: Picture = strokeDash(Dash.dashed)

  /** Dots the outline with [[Dash.dotted]]. */
  def dotted: Picture = strokeDash(Dash.dotted)

  /** Strokes the outline solid, clearing any inherited dash. */
  def solidStroke: Picture = styled(StylePatch(dash = Some(None)))

  /** Sets the font text is drawn in. */
  def font(f: Font): Picture = styled(StylePatch(font = Some(f)))

  /** Sets the text scale. It must be finite and non-negative; that is checked when the picture is rendered or
    * measured, not here.
    */
  def fontScale(s: Double): Picture = styled(StylePatch(fontScale = Some(s)))

  /** Turns antialiased edges on or off. */
  def smooth(on: Boolean = true): Picture = styled(StylePatch(antialias = Some(on)))

  private def styled(patch: StylePatch): Picture = Picture.Styled(this, patch)

  private def clampWidth(width: Int): Int = math.max(1, width)

  /** Sends this scene to an independently implemented, destination-bound renderer.
    *
    * @throws IllegalArgumentException
    *   as [[Renderer.render]] does; anything the renderer's draw throws propagates.
    */
  def renderWith(renderer: Renderer): Unit = renderer.render(this)

  /** Draws this picture onto `image` (consumed) and returns the annotated image. The input image is released
    * on failure too.
    *
    * @throws IllegalArgumentException
    *   if a transform maps a coordinate, radius or text scale to a non-finite value, a text scale is
    *   negative, or the geometry exceeds the raster range or floating-point resolution.
    * @throws CvError.NativeCall
    *   if a native draw fails.
    */
  def renderOn(image: Image): Image = OpenCvRenderer.renderOn(this, image)

  /** Renders this picture onto a fresh `width`×`height` canvas filled with `background`.
    *
    * @throws IllegalArgumentException
    *   if width or height is not positive, or as [[renderOn]] does.
    * @throws CvError.NativeCall
    *   if allocating the canvas or a native draw fails.
    */
  def render(width: Int, height: Int, background: Color = Color.Black): Image =
    OpenCvRenderer.render(this, width, height, background)

object Picture:

  private[graphs] case object Empty extends Picture
  private[graphs] final case class Leaf(prim: Prim) extends Picture
  private[graphs] final case class Over(top: Picture, bottom: Picture) extends Picture
  private[graphs] final case class Styled(child: Picture, patch: StylePatch) extends Picture
  private[graphs] final case class Transformed(child: Picture, affine: Affine) extends Picture

  private[graphs] enum Prim:
    case Circle(center: Point, radius: Double)
    case Quad(rect: Rect)
    case Path(points: Seq[Point], closed: Boolean)
    case Text(text: String, at: Point)

  /** The empty picture — the identity for [[Picture.on]]. */
  val empty: Picture = Empty

  /** A circle of `radius` pixels around `center`.
    *
    * @throws IllegalArgumentException
    *   if `radius` is negative or not finite, or `center` is not finite.
    */
  def circle(center: Point, radius: Double): Picture =
    Rejected.requireRadius(radius)
    require(center.isFinite, s"circle center must be finite, got $center")
    Leaf(Prim.Circle(center, radius))

  /** The outline of `rect`, a closed shape that fills. */
  def rectangle(rect: Rect): Picture = Leaf(Prim.Quad(rect))

  /** A straight line from `from` to `to`.
    *
    * @throws IllegalArgumentException
    *   if either end is not finite.
    */
  def line(from: Point, to: Point): Picture = polyline(Seq(from, to))

  /** A path through `points`, joined back to the first point when `closed`; only a closed path fills.
    *
    * @throws IllegalArgumentException
    *   if any point is not finite.
    */
  def polyline(points: Seq[Point], closed: Boolean = false): Picture =
    Rejected.requireAll(points, "path coordinates must be finite")(_.isFinite)
    Leaf(Prim.Path(points, closed))

  /** A closed path through `points`, which fills.
    *
    * @throws IllegalArgumentException
    *   if any point is not finite.
    */
  def polygon(points: Seq[Point]): Picture = polyline(points, closed = true)

  /** `text` with its baseline starting at `at`. Text is painted with the stroke colour and ignores the fill.
    *
    * @throws IllegalArgumentException
    *   if `at` is not finite.
    */
  def text(text: String, at: Point): Picture =
    require(at.isFinite, s"text anchor must be finite, got $at")
    Leaf(Prim.Text(text, at))

  /** An ellipse with semi-axes `rx`/`ry`, `rotation` degrees turned. A closed shape, so it fills and dashes
    * like any polygon (it is drawn as a fine polyline, which keeps the styling uniform).
    *
    * @throws IllegalArgumentException
    *   if `center` is not finite, `segments` is not positive, a radius is negative or not finite, or an angle
    *   is not finite.
    */
  def ellipse(center: Point, rx: Double, ry: Double, rotation: Double = 0, segments: Int = 64): Picture =
    polygon(ellipsePoints(center, rx, ry, rotation, 0, 360, segments))

  /** An open elliptical arc from `startDegrees` to `endDegrees` (clockwise, since y is down).
    *
    * @throws IllegalArgumentException
    *   if `center` is not finite, `segments` is not positive, a radius is negative or not finite, or an angle
    *   is not finite.
    */
  def arc(
      center: Point,
      rx: Double,
      ry: Double,
      startDegrees: Double,
      endDegrees: Double,
      rotation: Double = 0,
      segments: Int = 48
  ): Picture =
    polyline(ellipsePoints(center, rx, ry, rotation, startDegrees, endDegrees, segments), closed = false)

  /** A filled pie slice: the arc from `startDegrees` to `endDegrees` closed back through the centre.
    *
    * @throws IllegalArgumentException
    *   if `center` is not finite, `segments` is not positive, a radius is negative or not finite, or an angle
    *   is not finite.
    */
  def sector(
      center: Point,
      rx: Double,
      ry: Double,
      startDegrees: Double,
      endDegrees: Double,
      rotation: Double = 0,
      segments: Int = 48
  ): Picture =
    polygon(center +: ellipsePoints(center, rx, ry, rotation, startDegrees, endDegrees, segments))

  /** A rectangle with rounded corners of the given `radius` (clamped to half the shorter side).
    *
    * @throws IllegalArgumentException
    *   if `radius` is negative or not finite.
    */
  def roundedRectangle(rect: Rect, radius: Double): Picture =
    Rejected.requireRadius(radius)
    val r = math.min(radius, math.min(rect.width, rect.height) / 2.0)
    val l = rect.x.toDouble
    val t = rect.y.toDouble
    val rt = rect.x.toDouble + rect.width
    val b = rect.y.toDouble + rect.height
    val corners = Seq(
      (Point(rt - r, t + r), 270.0, 360.0), // top-right
      (Point(rt - r, b - r), 0.0, 90.0), // bottom-right
      (Point(l + r, b - r), 90.0, 180.0), // bottom-left
      (Point(l + r, t + r), 180.0, 270.0) // top-left
    )
    polygon(corners.flatMap((c, s, e) => ellipsePoints(c, r, r, 0, s, e, RoundedCornerSegments)))

  /** A cubic Bézier curve through the two endpoints, pulled toward the two control points.
    *
    * @throws IllegalArgumentException
    *   if `segments` is not positive, or a sampled point is not finite.
    */
  def curve(p0: Point, c0: Point, c1: Point, p1: Point, segments: Int = 32): Picture =
    sampledCurve(segments) { t =>
      val u = 1 - t
      Point(
        u * u * u * p0.x + 3 * u * u * t * c0.x + 3 * u * t * t * c1.x + t * t * t * p1.x,
        u * u * u * p0.y + 3 * u * u * t * c0.y + 3 * u * t * t * c1.y + t * t * t * p1.y
      )
    }

  /** A quadratic Bézier curve from `p0` to `p1`, bent toward `control`.
    *
    * @throws IllegalArgumentException
    *   if `segments` is not positive, or a sampled point is not finite.
    */
  def quadraticCurve(p0: Point, control: Point, p1: Point, segments: Int = 24): Picture =
    sampledCurve(segments) { t =>
      val u = 1 - t
      Point(
        u * u * p0.x + 2 * u * t * control.x + t * t * p1.x,
        u * u * p0.y + 2 * u * t * control.y + t * t * p1.y
      )
    }

  /** A polyline through `at(t)` for `segments + 1` evenly spaced `t` in `[0, 1]`, endpoints included. */
  private def sampledCurve(segments: Int)(at: Double => Point): Picture =
    require(segments > 0, s"segments must be positive, got $segments")
    polyline((0 to segments).map(i => at(i.toDouble / segments)))

  /** A text label on a filled background box — the readable way to tag a detection. `at` is the box's
    * top-left; the box is sized to the text plus `padding` on every side.
    *
    * @throws IllegalArgumentException
    *   as [[PictureLayout.label]] does.
    */
  def label(
      text: String,
      at: Point,
      textColor: Color = Color.White,
      background: Color = Color.Black,
      padding: Int = PictureLayout.DefaultLabelPadding,
      fontScale: Double = PictureStyle.DefaultFontScale,
      font: Font = PictureStyle.DefaultFont
  ): Picture = PictureLayout.openCv.label(text, at, textColor, background, padding, fontScale, font)

  /** Vertices per quarter-circle corner of a [[roundedRectangle]]: smooth at typical radii, cheap to draw. */
  private val RoundedCornerSegments = 12

  /** Points along an elliptical arc from `startDegrees` to `endDegrees`, rotated `rotation` degrees. */
  private def ellipsePoints(
      center: Point,
      rx: Double,
      ry: Double,
      rotation: Double,
      startDegrees: Double,
      endDegrees: Double,
      segments: Int
  ): Seq[Point] =
    require(segments > 0, s"segments must be positive, got $segments")
    require(
      Rejected.isNonNegativeFinite(rx) && Rejected.isNonNegativeFinite(ry),
      s"radii must be finite and non-negative, got rx=$rx ry=$ry"
    )
    require(
      rotation.isFinite && startDegrees.isFinite && endDegrees.isFinite,
      s"angles must be finite, got rotation=$rotation start=$startDegrees end=$endDegrees"
    )
    val rot = math.toRadians(rotation)
    val cos = math.cos(rot)
    val sin = math.sin(rot)
    val a0 = math.toRadians(startDegrees)
    val a1 = math.toRadians(endDegrees)
    (0 to segments).map { i =>
      val a = a0 + (a1 - a0) * i / segments
      val ex = rx * math.cos(a)
      val ey = ry * math.sin(a)
      Point(center.x + ex * cos - ey * sin, center.y + ex * sin + ey * cos)
    }

  /** A white filled dot. The white fill is set at the leaf, so an outer `.fillColor` does not override it;
    * use [[marker]] for a coloured dot.
    *
    * @throws IllegalArgumentException
    *   if `radius` is negative or not finite, or `at` is not finite.
    */
  def dot(at: Point, radius: Double = 3): Picture = marker(at, Color.White, radius)

  /** A keypoint marker — a filled dot in `color`.
    *
    * @throws IllegalArgumentException
    *   if `radius` is negative or not finite, or `at` is not finite.
    */
  def marker(at: Point, color: Color, radius: Double = 3): Picture =
    circle(at, radius).fillColor(color).noStroke

  /** An X cross marker.
    *
    * @throws IllegalArgumentException
    *   if `at` or `size` gives a non-finite end.
    */
  def cross(at: Point, size: Double = 5): Picture =
    line(Point(at.x - size, at.y - size), Point(at.x + size, at.y + size))
      .on(line(Point(at.x - size, at.y + size), Point(at.x + size, at.y - size)))

  /** A line with an arrowhead at `to`.
    *
    * @throws IllegalArgumentException
    *   if an end, `headLength` or `headAngle` gives a non-finite point.
    */
  def arrow(from: Point, to: Point, headLength: Double = 12, headAngle: Double = 28): Picture =
    val angle = math.atan2(to.y - from.y, to.x - from.x)
    def wing(sign: Double): Point =
      polar(to, headLength, angle + math.Pi + sign * math.toRadians(headAngle))
    line(from, to).on(line(to, wing(1))).on(line(to, wing(-1)))

  /** A regular `sides`-gon inscribed in a circle of `radius`, `rotation` degrees turned.
    *
    * @throws IllegalArgumentException
    *   if `sides` is below 3, `radius` is negative or not finite, `rotation` is not finite, or a vertex is
    *   not finite.
    */
  def regularPolygon(center: Point, sides: Int, radius: Double, rotation: Double = 0): Picture =
    require(
      Rejected.isNonNegativeFinite(radius) && rotation.isFinite,
      s"invalid polygon geometry, got radius=$radius rotation=$rotation"
    )
    require(sides >= 3, s"a polygon needs at least 3 sides, got $sides")
    polygon(
      (0 until sides).map(i => polar(center, radius, math.toRadians(rotation) + 2 * math.Pi * i / sides))
    )

  /** A star with `points` points between `outer` and `inner` radii.
    *
    * @throws IllegalArgumentException
    *   if `points` is below 2 or above `Int.MaxValue / 2`, a radius is negative or not finite, `rotation` is
    *   not finite, or a vertex is not finite.
    */
  def star(center: Point, points: Int, outer: Double, inner: Double, rotation: Double = 0): Picture =
    require(
      Rejected.isNonNegativeFinite(outer) && Rejected.isNonNegativeFinite(inner) && rotation.isFinite,
      s"invalid star geometry, got outer=$outer inner=$inner rotation=$rotation"
    )
    require(points <= Int.MaxValue / 2, s"too many star points, got $points")
    require(points >= 2, s"a star needs at least 2 points, got $points")
    polygon((0 until points * 2).map { i =>
      val r = if i % 2 == 0 then outer else inner
      polar(center, r, math.toRadians(rotation) + math.Pi * i / points)
    })

  /** The point `radius` away from `center` at `radians` (clockwise from +x, since y is down). */
  private[graphs] def polar(center: Point, radius: Double, radians: Double): Point =
    Point(center.x + radius * math.cos(radians), center.y + radius * math.sin(radians))

  /** Overlays a group of pictures, the first at the bottom. */
  def all(pictures: Seq[Picture]): Picture = pictures.foldLeft(empty)((acc, p) => Over(p, acc))

  /** Lays `pictures` out in a grid of `columns` columns, row by row, with `gap` pixels between cells. Each
    * cell is the size of the largest picture, so ragged content still aligns.
    *
    * @throws IllegalArgumentException
    *   if `columns` is below 1, or measuring a picture fails as [[Picture.bounds]] does.
    */
  def grid(pictures: Seq[Picture], columns: Int, gap: Double = PictureLayout.DefaultGap): Picture =
    PictureLayout.openCv.grid(pictures, columns, gap)
