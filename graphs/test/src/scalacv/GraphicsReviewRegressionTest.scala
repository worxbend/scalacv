package scalacv

import scala.concurrent.duration.*
import scala.util.Using

import org.opencv.core.Core

import scalacv.graphs.*

class GraphicsReviewGeometryTest extends munit.FunSuite:

  test("labels resolve background before glyphs"):
    val r = RecordingRenderer(8, 10)
    r.layout.label("hi", Point(0, 0)).renderWith(r)
    r.primitives.head match
      case _: RenderPrimitive.Path => ()
      case other => fail(s"expected the background Path first, got $other")
    r.primitives.last match
      case _: RenderPrimitive.Text => ()
      case other => fail(s"expected the glyphs last, got $other")

  test("large groups and arbitrary deep transforms/styles are stack safe with painter order intact"):
    val r = RecordingRenderer(8, 10)
    val group = Picture.all((0 until 20000).map(i => Picture.circle(Point(i, 0), 1)))
    group.renderWith(r)
    assertEquals(r.commands.size, 20000)
    assertEquals(r.primitives.head, RenderPrimitive.Circle(Point(0, 0), 1))
    assertEquals(r.primitives.last, RenderPrimitive.Circle(Point(19999, 0), 1))
    assertEquals(group.bounds, Some(Bounds(-1, -1, 20000, 1)))
    val deep = (0 until 20000).foldLeft(Picture.circle(Point(0, 0), 1).strokeColor(Color.Red)) { (p, _) =>
      p.translate(1, 0).strokeColor(Color.Blue).on(Picture.empty)
    }
    val deepRecorder = RecordingRenderer(8, 10)
    deep.renderWith(deepRecorder)
    assertEquals(deepRecorder.commands.head.primitive, RenderPrimitive.Circle(Point(20000, 0), 1))
    assertEquals(deepRecorder.commands.head.style.strokeColor, Some(Color.Red))
    assertEquals(deep.bounds, Some(Bounds(19999, -1, 20001, 1)))

  test("dense and tiny charts stay geometrically inside their requested box"):
    val charts = Seq(
      Chart.bars(Seq.fill(10)(1.0), 20, 1, gap = Int.MaxValue),
      Chart.line(Seq(0.0, 1.0), 20, 1),
      Chart.area(Seq(0.0, 1.0), 20, 1),
      Chart.scatter(Seq((-Double.MaxValue, 0.0), (Double.MaxValue, 1.0)), 20, 1),
      Chart.pie(Seq(Double.MaxValue, Double.MaxValue), 20, 1)
    )
    charts.foreach { p =>
      val b = p.bounds.get
      assert(b.minX >= 0 && b.maxX <= 20 && b.minY >= 0 && b.maxY <= 1, b.toString)
    }
    intercept[IllegalArgumentException](Chart.bars(Seq.fill(21)(1.0), 20, 20))
    intercept[IllegalArgumentException](Chart.bars(Seq(1.0), 20, 20, gap = -1))

  test("invalid radii sampling and nonfinite chart values fail at construction"):
    val p = Point(0, 0)
    for r <- Seq(-1.0, Double.NaN, Double.PositiveInfinity) do
      intercept[IllegalArgumentException](Picture.circle(p, r))
      intercept[IllegalArgumentException](Picture.ellipse(p, r, 1))
      intercept[IllegalArgumentException](Picture.roundedRectangle(Rect(0, 0, 4, 4), r))
      intercept[IllegalArgumentException](Chart.scatter(Seq.empty, 20, 20, radius = r))
    for n <- Seq(0, -1) do
      intercept[IllegalArgumentException](Picture.curve(p, p, p, p, segments = n))
      intercept[IllegalArgumentException](Picture.quadraticCurve(p, p, p, segments = n))
      intercept[IllegalArgumentException](Picture.ellipse(p, 1, 1, segments = n))
      intercept[IllegalArgumentException](Picture.arc(p, 1, 1, 0, 90, segments = n))
    intercept[IllegalArgumentException](Chart.line(Seq(Double.NaN), 20, 20))
    intercept[IllegalArgumentException](Chart.pie(Seq(Double.PositiveInfinity), 20, 20))
    intercept[IllegalArgumentException](Picture.line(p, Point(Double.NaN, 0)))

  test("List-backed polyline bounds and oversized bars reject cleanly"):
    assertEquals(
      Picture.polyline(List(Point(1, 2), Point(-3, 5), Point(4, 0))).bounds,
      Some(Bounds(-3, 0, 4, 5))
    )
    assertEquals(Picture.polyline(List(Point(7, 9))).bounds, Some(Bounds(7, 9, 7, 9)))
    assertEquals(Picture.polyline(List.empty).bounds, None)
    assertEquals(Chart.bars(List(2.0, 1.0), 60, 50).bounds, Chart.bars(Vector(2.0, 1.0), 60, 50).bounds)
    val oversized = intercept[IllegalArgumentException](Chart.bars(List.fill(10000)(1.0), 20, 20))
    assert(oversized.getMessage.contains("got 10000 bars in width 20"), oversized.getMessage)

class GraphicsReviewRasterTest extends munit.FunSuite:
  override def beforeAll(): Unit = OpenCv.load()

  test("labels contain visible white glyphs on their background"):
    val img = Picture.label("HELLO", Point(4, 4), Color.White, Color.Blue).render(120, 50)
    try
      assert(Pixels.exists(img)((x, y) => Pixels.px(img, x, y).forall(_ > 240)))
      assert(img.mat.get(5, 5)(0) > 120)
    finally img.close()

  test("dash phase is invariant to straight edge tessellation including closing edges"):
    val sparse = Seq(Point(10, 10), Point(90, 10), Point(90, 50), Point(10, 50))
    val dense = sparse.zip(sparse.tail :+ sparse.head).flatMap { (a, b) =>
      (0 until 10).map(i => Point(a.x + (b.x - a.x) * i / 10, a.y + (b.y - a.y) * i / 10))
    }
    Using.Manager { use =>
      val a = use(Picture.polygon(sparse).strokeDash(Dash(7, 9)).smooth(false).render(100, 60))
      val b = use(Picture.polygon(dense).strokeDash(Dash(7, 9)).smooth(false).render(100, 60))
      assertEquals(Core.norm(a.mat, b.mat, Core.NORM_INF), 0.0)
    }.get

  test("clipping skips invisible work without resetting path phase"):
    val img = Picture
      .polyline(Seq(Point(-1000, 10), Point(-995, 10), Point(40, 10)))
      .strokeDash(Dash(6, 6))
      .smooth(false)
      .render(32, 24)
    try
      // Global path distance 1000 has phase four; x=0 is on, x=5 is off, x=10 is on.
      assert(img.mat.get(10, 0)(0) > 200)
      assertEquals(img.mat.get(10, 5)(0), 0.0)
      assert(img.mat.get(10, 10)(0) > 200)
    finally img.close()

  for distance <- Seq(1e18, 1e100); reverse <- Seq(false, true) do
    test(s"unresolvable intersecting dash coordinates fail explicitly: $distance reverse=$reverse"):
      val ends = Seq(Point(-distance, 10), Point(40, 10))
      val points = if reverse then ends.reverse else ends
      val error = intercept[IllegalArgumentException]:
        val img = Picture.polyline(points).strokeDash(Dash(6, 6)).smooth(false).render(32, 24)
        img.close()
      assert(error.getMessage.contains("floating-point resolution"))

  test("supported distant dash coordinates preserve phase in both directions"):
    for reverse <- Seq(false, true) do
      val ends = Seq(Point(-1e12, 10), Point(40, 10))
      val reference = Seq(Point(-1000, 10), Point(40, 10))
      def render(points: Seq[Point]): Image =
        Picture
          .polyline(if reverse then points.reverse else points)
          .strokeDash(Dash(6, 6))
          .smooth(false)
          .render(32, 24)
      Using.Manager { use =>
        val img = use(render(ends))
        val expected = use(render(reference))
        assert(Core.sumElems(img.mat).`val`(0) > 0)
        assertEquals(Core.norm(img.mat, expected.mat, Core.NORM_INF), 0.0)
      }.get

  test("entirely offscreen distant dashed edges remain harmless"):
    for distance <- Seq(1e18, 1e100); reverse <- Seq(false, true) do
      for ends <- Seq(
          Seq(Point(-distance, -10), Point(40, -10)),
          Seq(Point(-distance, 10), Point(-distance / 2, 10))
        )
      do
        val points = if reverse then ends.reverse else ends
        val img = Picture.polyline(points).strokeDash(Dash(6, 6)).smooth(false).render(32, 24)
        try assertEquals(Core.sumElems(img.mat).`val`(0), 0.0)
        finally img.close()

  test("tessellated curves have real dash gaps"):
    val p = Picture.ellipse(Point(60, 60), 40, 30, segments = 256).smooth(false)
    Using.Manager { use =>
      val solid = use(p.render(120, 120))
      val dashed = use(p.strokeDash(Dash(8, 12)).render(120, 120))
      val s = Core.sumElems(solid.mat).`val`(0)
      val d = Core.sumElems(dashed.mat).`val`(0)
      assert(d > 0 && d < s * 0.8)
    }.get

  test("overflowing dash periods and distant off-canvas edges finish in a bounded subprocess"):
    val probe = ChildJvm.run(
      "scalacv.GraphicsDashTimeoutProbe",
      jvmArgs = Seq.empty,
      classpath = ChildJvm.classpathEntries(getClass.getClassLoader),
      timeout = 15.seconds
    )
    assertEquals(probe.exitCode, 0, probe.log)

object GraphicsDashTimeoutProbe:
  def main(args: Array[String]): Unit =
    OpenCv.load()
    for dash <- Seq(Dash(Int.MaxValue, 1), Dash(Int.MaxValue, Int.MaxValue), Dash(1, 1)) do
      val p = Picture.polyline(Seq(Point(-1e12, 10), Point(10, 10), Point(20, 10)))
      val img = p.strokeDash(dash).smooth(false).render(32, 32)
      try assert(img.width == 32)
      finally img.close()
    val short = Picture.line(Point(0, 10), Point(20, 10)).strokeDash(Dash(Int.MaxValue, 1)).render(32, 32)
    try assert(short.mat.get(10, 10)(0) > 200)
    finally short.close()

class GraphicsListBackedRenderTest extends munit.FunSuite:
  override def beforeAll(): Unit = OpenCv.load()

  private def assertSamePixels(actualPic: Picture, expectedPic: Picture, w: Int, h: Int): Unit =
    Using.Manager { use =>
      val a = use(actualPic.render(w, h))
      val b = use(expectedPic.render(w, h))
      assertEquals(Core.norm(a.mat, b.mat, Core.NORM_INF), 0.0)
    }.get

  test("List-backed open, closed, dashed, and clipped paths render identically to Vector-backed paths"):
    val pts = List(Point(8, 8), Point(52, 12), Point(44, 48), Point(12, 42))
    val vecPts = pts.toVector
    assertSamePixels(
      Picture.polyline(pts).strokeColor(Color.White),
      Picture.polyline(vecPts).strokeColor(Color.White),
      64,
      64
    )
    assertSamePixels(
      Picture.polygon(pts).strokeColor(Color.White).noFill,
      Picture.polygon(vecPts).strokeColor(Color.White).noFill,
      64,
      64
    )
    assertSamePixels(
      Picture.polygon(pts).strokeDash(Dash(5, 4)).strokeColor(Color.Green).noFill,
      Picture.polygon(vecPts).strokeDash(Dash(5, 4)).strokeColor(Color.Green).noFill,
      64,
      64
    )
    val twoPts = List(Point(10, 20), Point(50, 20))
    assertSamePixels(
      Picture.polygon(twoPts).strokeDash(Dash(6, 5)).strokeColor(Color.Red).noFill,
      Picture.polygon(twoPts.toVector).strokeDash(Dash(6, 5)).strokeColor(Color.Red).noFill,
      64,
      40
    )
    val clippedPts = List(Point(-1e12, 16), Point(16, 16), Point(48, 32))
    assertSamePixels(
      Picture.polyline(clippedPts).strokeColor(Color.White),
      Picture.polyline(clippedPts.toVector).strokeColor(Color.White),
      64,
      48
    )

  test("Chart.pie with List-backed values and palette renders identically to Vector-backed inputs"):
    val values = List.fill(16)(1.0)
    val palette = List(Color.White, Color.Red, Color.Green)
    assertSamePixels(
      Chart.pie(values, 80, 80, palette),
      Chart.pie(values.toVector, 80, 80, palette.toVector),
      80,
      80
    )

class GraphicsPreconditionMessageTest extends munit.FunSuite:

  test("a fixed-sentence precondition names the rejected value"):
    val radius = intercept[IllegalArgumentException](Picture.circle(Point(0, 0), -2))
    assert(radius.getMessage.contains("got -2.0"), radius.getMessage)
    val cache = intercept[IllegalArgumentException](new TextMetricCache(TextMeasurer.openCv, -3, 1))
    assert(cache.getMessage.contains("got -3"), cache.getMessage)

  test("a sequence precondition names the first rejected element and its index"):
    val path = intercept[IllegalArgumentException](
      Picture.polyline(Seq(Point(0, 0), Point(Double.NaN, 1), Point(Double.PositiveInfinity, 2)))
    )
    assert(path.getMessage.contains("at index 1"), path.getMessage)
    assert(path.getMessage.contains("NaN"), path.getMessage)
    val chart = intercept[IllegalArgumentException](Chart.line(Seq(1.0, Double.NegativeInfinity), 10, 10))
    assert(chart.getMessage.contains("got -Infinity at index 1"), chart.getMessage)

  test("histogram rejects a bin count outside 1..width and a non-finite datum, naming its index"):
    Rejects.rejects("a histogram needs at least one bin, got 0")(Chart.histogram(Seq(1.0), 0, 10, 10))
    Rejects.rejects("got 11 bins in width 10")(Chart.histogram(Seq(1.0), 11, 10, 10))
    Rejects.rejects("histogram data must be finite, got NaN at index 1"):
      Chart.histogram(Seq(1.0, Double.NaN), 2, 10, 10)

  test("scatter rejects a non-finite point, naming its index"):
    Rejects.rejects("scatter values must be finite, got (1.0,Infinity) at index 1"):
      Chart.scatter(Seq((0.0, 0.0), (1.0, Double.PositiveInfinity)), 10, 10)

class GraphicsRasterRangeTest extends munit.FunSuite:
  override def beforeAll(): Unit = OpenCv.load()

  test("a solid stroke ending beyond the Int range is clipped, not wrapped"):
    val img = Picture.line(Point(5, 10), Point(3e9, 10)).strokeColor(Color.White).render(32, 20)
    try assert(img.mat.get(10, 20)(0) > 200, img.mat.get(10, 20).toList)
    finally img.close()

  test("a text anchor beyond the raster range is rejected like a circle centre"):
    Rejects.rejects("text anchor exceeds raster range"):
      Picture.text("hello", Point(0, 20)).translate(3e9, 0).render(100, 100)

  test("a filled polygon vertex beyond the Int range is rejected"):
    val polygon = Picture.polygon(Seq(Point(0, 0), Point(4e9, 2e9), Point(0, 10))).fillColor(Color.Red)
    intercept[IllegalArgumentException](polygon.render(32, 20).close())

  test("a label anchor beyond the Int range is rejected, naming the anchor"):
    val e = intercept[IllegalArgumentException](Picture.label("hi", Point(4294967306.0, 0)))
    assert(e.getMessage.contains("`at`"), e.getMessage)

  test("a negative label padding is rejected, naming the padding"):
    val e = intercept[IllegalArgumentException](Picture.label("hi", Point(0, 0), padding = -20))
    assert(e.getMessage.contains("padding") && e.getMessage.contains("-20"), e.getMessage)

  test("a small-magnitude bar series is still scaled to the tallest bar"):
    val b = Chart.bars(Seq(1e-10, 5e-11), 20, 100).bounds.get
    assertEquals(b.height, 98.0)
