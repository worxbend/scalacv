package scalacv

import scalacv.BoundsAssertions.assertBoundsNear
import scalacv.Pixels.assertIdentical
import scalacv.RecordingRenderer.Recorded
import scalacv.TestEither.orFail
import scalacv.graphs.*

/** These contracts deliberately never load OpenCV or allocate an Image. */
class RendererContractTest extends munit.FunSuite:

  override def beforeAll(): Unit = assert(!OpenCv.isLoaded)
  override def afterAll(): Unit = assert(!OpenCv.isLoaded)

  test("an independent renderer receives ordered, transformed primitives and inherited styles"):
    val renderer = RecordingRenderer(10, 8)
    val picture = Picture
      .circle(Point(2, 3), 4)
      .fillColor(Color.Red)
      .noStroke
      .on(Picture.line(Point(0, 0), Point(4, 0)).strokeColor(Color.Green))
      .strokeWidth(3)
      .scale(2)
      .translate(10, 20)

    picture.renderWith(renderer)

    assertEquals(
      renderer.primitives.toList,
      List(
        RenderPrimitive.Path(Seq(Point(10, 20), Point(18, 20)), closed = false),
        RenderPrimitive.Circle(Point(14, 26), 8)
      )
    )
    assertEquals(renderer.commands.head.style.strokeColor, Some(Color.Green))
    assertEquals(renderer.commands.head.style.strokeWidth, 3)
    assertEquals(renderer.commands.last.style.fill, Some(Color.Red))
    assertEquals(renderer.commands.last.style.strokeColor, None)
    assertEquals(renderer.commands.last.style.strokeWidth, 3)

  test("styled scenes are immutable values that replay identical resolved commands"):
    def scene = Picture
      .line(Point(1, 2), Point(5, 2))
      .stroke(Color.Red, 3)
      .strokeDash(Dash(4, 2))
      .smooth(false)
      .on(Picture.circle(Point(8, 9), 2).noFill.solidStroke)
      .fillColor(Color.Blue)
      .dashed
    val first = scene
    val second = scene
    assertEquals(first, second)
    val a = RecordingRenderer(10, 8)
    val b = RecordingRenderer(10, 8)
    first.renderWith(a)
    second.renderWith(b)
    assertEquals(a.commands.toList, b.commands.toList)
    assertEquals(a.commands.head.style.fill, None)
    assertEquals(a.commands.head.style.dash, None)
    assertEquals(a.commands.last.style.strokeColor, Some(Color.Red))
    assertEquals(a.commands.last.style.dash, Some(Dash(4, 2)))
    assertEquals(a.commands.last.style.antialias, false)

  test("text bounds use the renderer's metrics at the transformed anchor and scale"):
    val renderer = RecordingRenderer(10, 8)
    val picture = Picture
      .text("ab", Point(10, 20))
      .font(Font.Duplex)
      .fontScale(1.5)
      .scale(2)
      .rotate(90)
      .translate(100, 0)
    val bounds = renderer.layout.bounds(picture).orFail("picture bounds")
    assertBoundsNear(bounds, Bounds(60, -4, 120, 22))
    picture.renderWith(renderer)
    val (text, at, style) = renderer.commands.toList match
      case List(Recorded(RenderPrimitive.Text(t, p), s)) => (t, p, s)
      case other => fail(s"expected single Text command, got $other")
    assertEquals(text, "ab")
    assertEqualsDouble(at.x, 60, 1e-9)
    assertEqualsDouble(at.y, 20, 1e-9)
    assertEquals(style.font, Font.Duplex)
    assertEqualsDouble(style.fontScale, 3, 1e-9)

  test("layout combinators use one explicitly supplied measurer, including labels and grids"):
    val layout = RecordingRenderer(10, 8).layout
    val square = Picture.rectangle(Rect(0, 0, 20, 10))
    val text = Picture.text("ab", Point(0, 0))
    assertEquals(layout.bounds(layout.beside(square, text, gap = 5)), Some(Bounds(0, 0, 35, 10)))
    assertEquals(layout.bounds(layout.above(square, text, gap = 5)), Some(Bounds(0, 0, 20, 21)))
    assertEquals(
      layout.bounds(layout.grid(Seq(text, square), columns = 2, gap = 3)),
      Some(Bounds(0, 0, 43, 10))
    )
    val label = layout.label("ab", Point(4, 5), padding = 3, fontScale = 1)
    assertEquals(layout.bounds(label), Some(Bounds(4, 5, 30, 21)))

  test("rotated rectangle bounds enclose every rendered corner"):
    val renderer = RecordingRenderer(10, 8)
    val picture = Picture.rectangle(Rect(0, 0, 20, 10)).rotate(45)
    picture.renderWith(renderer)
    val corners = renderer.commands.toList match
      case List(Recorded(RenderPrimitive.Path(pts, true), _)) => pts
      case other => fail(s"expected single closed Path command, got $other")
    val bounds = renderer.layout.bounds(picture).orFail("picture bounds")
    assertBoundsNear(
      bounds,
      Bounds(corners.map(_.x).min, corners.map(_.y).min, corners.map(_.x).max, corners.map(_.y).max)
    )

  test("rectangle geometry does not wrap at Int.MaxValue"):
    val rect = Rect(Int.MaxValue - 2, Int.MaxValue - 2, 10, 20)
    for picture <- Seq(Picture.rectangle(rect), Picture.roundedRectangle(rect, radius = 2)) do
      val renderer = RecordingRenderer(10, 8)
      picture.renderWith(renderer)
      val corners = renderer.commands.toList match
        case List(Recorded(RenderPrimitive.Path(pts, true), _)) => pts
        case other => fail(s"expected single closed Path command, got $other")
      val bounds = renderer.layout.bounds(picture).orFail("picture bounds")
      assertBoundsNear(
        bounds,
        Bounds(rect.x.toDouble, rect.y.toDouble, rect.bottomRight.x, rect.bottomRight.y),
        tolerance = 1e-6
      )
      assertEqualsDouble(corners.map(_.x).max, rect.bottomRight.x, 1e-6)
      assertEqualsDouble(corners.map(_.y).max, rect.bottomRight.y, 1e-6)

  test("shape-only bounds and layout do not need native loading or text metrics"):
    val failOnText = new TextMeasurer:
      def measure(text: String, font: Font, scale: Double): TextMetrics =
        fail("a shape asked for text metrics")
    val layout = new PictureLayout(failOnText)
    val circle = Picture.circle(Point(10, 20), 4).rotate(45, Point(10, 20)).scale(2).strokeWidth(50)
    val bounds = circle.bounds.orFail("circle bounds")
    assertBoundsNear(bounds, Bounds(12, 32, 28, 48))
    assertEquals(layout.bounds(circle), circle.bounds)
    assertEquals(layout.bounds(Picture.empty), None)
    assertEquals(layout.bounds(Picture.polyline(Seq.empty)), None)
    assertEquals(layout.bounds(layout.beside(Picture.empty, circle)), circle.bounds)
    assertEquals(layout.bounds(layout.above(circle, Picture.polygon(Seq.empty))), circle.bounds)
    assertEquals(layout.bounds(layout.grid(Seq.empty, columns = 2)), None)
    intercept[IllegalArgumentException](layout.grid(Seq(circle), columns = 0))

  test("label rejects a non-finite or negative font scale before measuring"):
    var measuredScales = Vector.empty[Double]
    val recording = new TextMeasurer:
      def measure(text: String, font: Font, scale: Double): TextMetrics =
        measuredScales :+= scale
        TextMetrics(Size(10, 8), 3)
    val layout = new PictureLayout(recording)
    for scale <- Seq(Double.NaN, -1.0, Double.PositiveInfinity) do
      val error = intercept[IllegalArgumentException](layout.label("ab", Point(0, 0), fontScale = scale))
      assert(error.getMessage.contains("font scale"), error.getMessage)
    assertEquals(measuredScales, Vector.empty)
    val _ = layout.label("ab", Point(0, 0), fontScale = 0)
    assertEquals(measuredScales, Vector(0.0))

  test("an arrow is its shaft over two wings swept back from the tip by the head angle"):
    val renderer = RecordingRenderer(10, 8)
    Picture.arrow(Point(0, 0), Point(10, 0), headLength = 4, headAngle = 60).renderWith(renderer)
    val paths = renderer.primitives.toList.collect { case RenderPrimitive.Path(points, false) => points }
    assertEquals(renderer.primitives.size, 3)
    assertEquals(paths.size, 3)
    val tip = Point(10, 0)
    val leftWing = Point(8, -2 * math.sqrt(3))
    val rightWing = Point(8, 2 * math.sqrt(3))
    val expected = List(Seq(tip, rightWing), Seq(tip, leftWing), Seq(Point(0, 0), tip))
    for (actualPath, expectedPath) <- paths.zip(expected) do
      assertEquals(actualPath.size, expectedPath.size)
      for (actual, wanted) <- actualPath.zip(expectedPath) do
        assertEqualsDouble(actual.x, wanted.x, 1e-9)
        assertEqualsDouble(actual.y, wanted.y, 1e-9)

  test("a cross is two diagonals spanning size either side of its centre"):
    val renderer = RecordingRenderer(10, 8)
    val cross = Picture.cross(Point(10, 20), size = 3)
    cross.renderWith(renderer)
    val paths = renderer.primitives.toList.collect { case RenderPrimitive.Path(points, false) => points }
    assertEquals(paths.toSet, Set(Seq(Point(7, 17), Point(13, 23)), Seq(Point(7, 23), Point(13, 17))))
    assertEquals(cross.bounds, Some(Bounds(7, 17, 13, 23)))

  test("dotted sets the dotted dash and an inner solidStroke overrides an outer dotted"):
    val renderer = RecordingRenderer(10, 8)
    val segment = Picture.line(Point(0, 0), Point(4, 0))
    segment.dotted.on(segment.solidStroke.dotted).renderWith(renderer)
    assertEquals(renderer.commands.map(_.style.dash).toList, List(None, Some(Dash.dotted)))

  test("bounds union encloses both boxes and the centre is the midpoint of each axis"):
    val box = Bounds(0, 2, 4, 6)
    assertEquals(box.union(Bounds(-1, 3, 2, 10)), Bounds(-1, 2, 4, 10))
    assertEquals(box.union(box), box)
    assertEqualsDouble(box.centerX, 2, 0)
    assertEqualsDouble(box.centerY, 4, 0)

  test("rgb is an opaque colour"):
    assertEquals(Color.rgb(1, 2, 3), Color(1, 2, 3, 255))

/** Native contracts run separately so the pure renderer suite cannot inherit a loaded OpenCV library. */
class OpenCvRendererContractTest extends munit.FunSuite:
  override def beforeAll(): Unit = OpenCv.load()

  test("the explicit OpenCV backend retains image consumption and the convenience pixels"):
    val picture = Picture
      .circle(Point(24, 20), 10)
      .fillColor(Color.Red.withAlpha(128))
      .noStroke
      .on(Picture.rectangle(Rect(4, 4, 40, 30)).stroke(Color.Green, 4).dashed)
      .on(Picture.text("Ag", Point(10, 38)).fontScale(0.7).strokeColor(Color.White))
    Image.scoped(picture.render(64, 48)): reference =>
      val base = Image.blank(64, 48, Scalar.Black)
      Image.scoped(OpenCvRenderer.renderOn(picture, base)): explicit =>
        intercept[IllegalStateException](base.width)
        assertIdentical(explicit, reference)
      Image.scoped(OpenCvRenderer.render(picture, 64, 48))(fresh => assertIdentical(fresh, reference))

  test("the OpenCV backend exposes the same one-pixel Hershey text metrics as Draw"):
    assertEquals(
      OpenCvRenderer.textMeasurer.measure("Ag", Font.Duplex, 1.5),
      Draw.textSize("Ag", Font.Duplex, 1.5)
    )
