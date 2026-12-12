package scalacv

import scala.util.Using

import org.opencv.core.{CvType, Mat, Point as CvPoint, Scalar as CvScalar}
import org.opencv.imgproc.Imgproc

import scalacv.Rejects.rejects
import scalacv.TestEither.orFail

/** Fixtures are drawn, not loaded. There is no test image in this repo by design, and a synthetic one is also
  * the only way to assert an *exact* bounding rect.
  */
class ContoursTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private val canvasSize = (120, 200) // rows x cols

  /** A black single-channel canvas. `CV_8UC1` because findContours accepts nothing wider. */
  private def blackCanvas(): Mat =
    Mat.zeros(canvasSize._1, canvasSize._2, CvType.CV_8UC1)

  /** Fills `rect` with `value`. Drawn corner-to-corner inclusive, so the shape really is w x h pixels. */
  private def fill(m: Mat, rect: Rect, value: Double = 255): Unit =
    Imgproc.rectangle(
      m,
      CvPoint(rect.x.toDouble, rect.y.toDouble),
      CvPoint((rect.x + rect.width - 1).toDouble, (rect.y + rect.height - 1).toDouble),
      CvScalar(value),
      -1 // FILLED
    )

  private val boxA = Rect(10, 10, 40, 30)
  private val boxB = Rect(100, 60, 50, 20)

  /** OpenCV's contour order is a scan-order artefact, not a promise; sort so assertions are stable. */
  private def sorted(cs: Seq[Contour]): Seq[Contour] = cs.sortBy(_.boundingRect.x)

  test("two filled rectangles yield exactly two contours with the right bounding rects"):
    Using.resource(Managed(blackCanvas())): canvas =>
      fill(canvas.get, boxA)
      fill(canvas.get, boxB)

      val contours = sorted(canvas.get.findContours())
      assertEquals(contours.size, 2)
      assertEquals(contours.head.boundingRect, boxA)
      assertEquals(contours(1).boundingRect, boxB)

  test("area and perimeter match the shoelace values for a known rectangle"):
    Using.resource(Managed(blackCanvas())): canvas =>
      fill(canvas.get, boxA)

      val c = canvas.get.findContours().head
      // contourArea measures between the centres of the boundary pixels, so a 40x30 block of
      // pixels encloses 39 x 29 — this is OpenCV's definition, not an off-by-one.
      assertEqualsDouble(c.area, 39.0 * 29.0, 0.001)
      assertEqualsDouble(c.perimeter, 2 * (39.0 + 29.0), 0.001)

  test("CHAIN_APPROX_SIMPLE collapses an axis-aligned rectangle to its four corners"):
    Using.resource(Managed(blackCanvas())): canvas =>
      fill(canvas.get, boxA)

      val simple = canvas.get.findContours().head
      assertEquals(simple.points.size, 4)

      val full = canvas.get.findContours(approximation = ContourApproximation.None).head
      assertEquals(full.points.size, 2 * (40 + 30) - 4) // the whole pixel chain, corners once each

  test("a uniform image has no contours"):
    Using.resource(Managed(blackCanvas())): canvas =>
      assertEquals(canvas.get.findContours(), Seq.empty[Contour])

  test("External returns only the outer outline; Tree also returns the hole"):
    Using.resource(Managed(blackCanvas())): canvas =>
      fill(canvas.get, boxA)
      fill(canvas.get, Rect(boxA.x + 10, boxA.y + 10, 10, 10), value = 0) // punch a hole

      assertEquals(canvas.get.findContours(ContourRetrieval.External).size, 1)
      assertEquals(canvas.get.findContours(ContourRetrieval.Tree).size, 2)

  test("contours outlive the Mat they came from"):
    val canvas = Managed(blackCanvas())
    fill(canvas.get, boxA)
    val contours = canvas.get.findContours()
    canvas.release()

    // If Contour held a native handle rather than copied data, this would segfault.
    assertEquals(contours.head.boundingRect, boxA)
    assertEqualsDouble(contours.head.area, 39.0 * 29.0, 0.001)

  test("an empty Mat is a programmer error, not a native crash"):
    Using.resource(Managed(Mat())): m =>
      val e = intercept[IllegalArgumentException](m.get.findContours())
      assert(e.getMessage.contains("needs a non-empty"), e.getMessage)
      // The shared Preconditions check names the operation — pin that, since the message is the
      // only thing a caller has to grep for. (require prefixes it with "requirement failed: ".)
      assert(e.getMessage.contains("findContours"), e.getMessage)

  test("a multi-channel input surfaces as a named CvError rather than a raw CvException"):
    Using.resource(Managed(Mat.zeros(16, 16, CvType.CV_8UC3))): m =>
      val e = intercept[CvError.NativeCall](m.get.findContours())
      assertEquals(e.operation, "findContours")

  test("a hand-built empty Contour measures zero without touching native code"):
    val c = Contour(Seq.empty)
    assert(c.isEmpty)
    assertEquals(c.boundingRect, Rect(0, 0, 0, 0))
    assertEqualsDouble(c.area, 0.0, 0.0)
    assertEqualsDouble(c.perimeter, 0.0, 0.0)
    assertEquals(c.centroid, None)
    assert(c.convexHull.isEmpty)
    assert(c.approx(1.0).isEmpty)

  test("a Contour built from a mutable buffer is insulated from later edits to the buffer"):
    // Construction copies the points into an immutable Vector: without the copy the lazy metrics would
    // observe whatever the caller's buffer holds at measurement time, not at construction time. The Seq is
    // a zero-copy view over the array, so mutating the array is visible through any reference that kept it.
    val backing = Array(Point(0, 0), Point(4, 0), Point(4, 3))
    val c = Contour(scala.collection.immutable.ArraySeq.unsafeWrapArray(backing))
    val before = c.points
    backing(0) = Point(-50, -50)
    assertEquals(c.points, before)
    assertEquals(c.points, Seq(Point(0, 0), Point(4, 0), Point(4, 3)))
    assertEqualsDouble(c.area, 6.0, 0.001) // the original 3-4-5-right-triangle half, not the mutated buffer

  test("a hand-built contour with fractional points is measured without truncating them"):
    // Truncated to Int every point here collapses onto the origin, leaving no area and no centroid.
    val sliver = Contour(Seq(Point(0, 0), Point(0.9, 0), Point(0.9, 0.9)))
    assert(sliver.area > 0, s"area ${sliver.area}")
    assert(sliver.centroid.isDefined)
    assertEquals(sliver.boundingRect, Rect(0, 0, 1, 1))

  test("centroid of a rectangle is its geometric centre"):
    Using.resource(Managed(blackCanvas())): canvas =>
      fill(canvas.get, boxA) // corners at pixel centres (10,10)..(49,39)
      val c = canvas.get.findContours().head
      val centre = c.centroid.orFail("a centroid for the filled rectangle")
      assertEqualsDouble(centre.x, (10 + 49) / 2.0, 0.5)
      assertEqualsDouble(centre.y, (10 + 39) / 2.0, 0.5)

  test("centroid is None for a degenerate (collinear) contour where m00 is zero"):
    // Three collinear points enclose no area, so the moment m00 is 0 and the centroid is undefined.
    val line = Contour(Seq(Point(0, 0), Point(5, 0), Point(10, 0)))
    assertEquals(line.centroid, None)

  test("convex hull of a rectangle is its four corners and encloses the original"):
    Using.resource(Managed(blackCanvas())): canvas =>
      fill(canvas.get, boxA)
      val hull = canvas.get.findContours().head.convexHull
      assertEquals(hull.points.size, 4)
      assertEquals(hull.boundingRect, boxA)

  test("convex hull of a concave (L-shaped) contour drops the reflex vertex"):
    // An L has six corners, one of them the reflex vertex (10,10) that pokes inward. The hull drops exactly
    // that vertex and fills the notch back in, so it has fewer points and a larger area.
    val l = Contour(Seq(Point(0, 0), Point(40, 0), Point(40, 10), Point(10, 10), Point(10, 40), Point(0, 40)))
    val hull = l.convexHull
    assert(!hull.points.contains(Point(10, 10)), s"the reflex vertex should be dropped, got ${hull.points}")
    assert(
      hull.points.size < l.points.size,
      s"hull ${hull.points.size} should be smaller than the L's ${l.points.size}"
    )
    assert(hull.area > l.area, s"hull area ${hull.area} should exceed L area ${l.area}")

  /** Shoelace sum without the absolute value: its sign is the vertex orientation. */
  private def signedArea(c: Contour): Double =
    val ps = c.points
    ps.indices.map(i => ps(i).x * ps((i + 1) % ps.size).y - ps((i + 1) % ps.size).x * ps(i).y).sum / 2

  private val lShape =
    Seq(Point(0, 0), Point(40, 0), Point(40, 10), Point(10, 10), Point(10, 40), Point(0, 40))

  test("convex hull of an integral contour keeps the OpenCV vertices"):
    assertEquals(
      Contour(lShape).convexHull.points.toSet,
      Set(Point(0, 0), Point(40, 0), Point(40, 10), Point(10, 40), Point(0, 40))
    )

  test("convex hull of a fractional contour keeps vertices that truncation would collapse"):
    // Truncated toward zero these become (0,0), (0,5), (0,5): a degenerate two-point hull.
    val hull = Contour(Seq(Point(0, 0), Point(0.9, 5), Point(0.1, 5))).convexHull
    assertEquals(hull.points.size, 3)
    assertEqualsDouble(hull.area, 2.0, 1e-6) // measured through a float MatOfPoint2f

  test("convex hull of a fractional contour matches the integral hull's vertices and orientation"):
    val integral = Contour(lShape).convexHull
    val fractional = Contour(lShape.map(_ + Point(0.5, 0.5))).convexHull
    assertEquals(fractional.points.toSet, integral.points.map(_ + Point(0.5, 0.5)).toSet)
    assertEquals(math.signum(signedArea(fractional)), math.signum(signedArea(integral)))

  test("convex hull of fractional duplicate and collinear points keeps only the extreme points"):
    val run = Contour(Seq(Point(0.5, 0), Point(1.5, 0), Point(1.5, 0), Point(2.5, 0), Point(0.5, 0)))
    assertEquals(run.convexHull.points.toSet, Set(Point(0.5, 0), Point(2.5, 0)))

  test("convex hull of whole points beyond Int range is not wrapped by the native int cast"):
    val wide = Contour(Seq(Point(0, 0), Point(3e9, 0), Point(4e9, 0), Point(0, 10)))
    val hull = wide.convexHull.points.toSet
    assert(hull.contains(Point(4e9, 0)), hull)
    assert(!hull.contains(Point(3e9, 0)), hull)

  test("convex hull rejects a NaN point with an IllegalArgumentException naming it"):
    val e = intercept[IllegalArgumentException](Contour(Seq(Point(0, 0), Point(Double.NaN, 1))).convexHull)
    assert(e.getMessage.contains("points(1)"), e.getMessage)

  test("boundingRect preserves exact int32 coordinates above Float32 precision (2^24) and at Int.MaxValue"):
    val aboveFloat24 = Contour(Seq(Point(0, 0), Point(20_000_001, 0)))
    assertEquals(aboveFloat24.boundingRect, Rect(0, 0, 20_000_002, 1))

    val oddBoxAboveFloat24 =
      Contour(Seq(Point(20_000_001, 20_000_003), Point(20_000_005, 20_000_007)))
    assertEquals(oddBoxAboveFloat24.boundingRect, Rect(20_000_001, 20_000_003, 5, 5))

    val atIntMax = Contour(Seq(Point(Int.MaxValue.toDouble, 0)))
    assertEquals(atIntMax.boundingRect, Rect(Int.MaxValue, 0, 1, 1))

    val nearIntMax = Contour(Seq(Point(Int.MaxValue.toDouble - 3, 0), Point(Int.MaxValue.toDouble, 0)))
    assertEquals(nearIntMax.boundingRect, Rect(Int.MaxValue - 3, 0, 4, 1))

  test("boundingRect rejects out-of-range and NaN points with an IllegalArgumentException naming them"):
    val outOfRange =
      intercept[IllegalArgumentException](Contour(Seq(Point(0, 0), Point(4e9, 0))).boundingRect)
    assert(outOfRange.getMessage.contains("points(1)"), outOfRange.getMessage)
    val nan = intercept[IllegalArgumentException](Contour(Seq(Point(Double.NaN, 0))).boundingRect)
    assert(nan.getMessage.contains("points(0)"), nan.getMessage)

  test(
    "boundingRect floors fractional coordinates near Int.MaxValue without Float32 rounding past Int.MaxValue"
  ):
    val nearMaxFrac = Contour(Seq(Point(2147483646.5, 0)))
    assertEquals(nearMaxFrac.boundingRect, Rect(2147483646, 0, 1, 1))

    val spanToMax = Contour(Seq(Point(2147483646.9, 0), Point(2147483647.0, 0)))
    assertEquals(spanToMax.boundingRect, Rect(2147483646, 0, 2, 1))

    val aboveFloat24Frac = Contour(Seq(Point(20_000_001.5, 0)))
    assertEquals(aboveFloat24Frac.boundingRect, Rect(20_000_001, 0, 1, 1))

    val negFrac = Contour(Seq(Point(-0.5, -0.5), Point(0.9, 0.9)))
    assertEquals(negFrac.boundingRect, Rect(-1, -1, 2, 2))

  test("area, perimeter, centroid, and approx reject coordinates beyond Float range"):
    val huge = Contour(Seq(Point(0, 0), Point(1e40, 0), Point(0, -1e40)))
    Seq(
      "area" -> (() => huge.area),
      "perimeter" -> (() => huge.perimeter),
      "centroid" -> (() => huge.centroid),
      "approx" -> (() => huge.approx(1.0))
    ).foreach: (op, eval) =>
      val e = intercept[IllegalArgumentException](eval())
      assert(e.getMessage.contains(op), s"expected $op in ${e.getMessage}")
      assert(e.getMessage.contains("points(1)"), s"expected points(1) in ${e.getMessage}")

  test("convex hull on 1e200-scale coordinates drops interior and reflex vertices without NaN overflow"):
    val concaveScaled = Contour(
      Seq(
        Point(0, 0),
        Point(4e200, 0),
        Point(4e200, 1e200),
        Point(2e200, 2e200),
        Point(1e200, 4e200),
        Point(0, 4e200)
      )
    )
    val hull = concaveScaled.convexHull.points.toSet
    assert(!hull.contains(Point(2e200, 2e200)), s"reflex/interior vertex should be dropped, got $hull")
    assertEquals(
      hull,
      Set(Point(0, 0), Point(4e200, 0), Point(4e200, 1e200), Point(1e200, 4e200), Point(0, 4e200))
    )

    val lScaled = Contour(lShape.map(_.scale(1e200)))
    assertEquals(
      lScaled.convexHull.points.toSet,
      lShape.filterNot(_ == Point(10, 10)).map(_.scale(1e200)).toSet
    )

    val extremeDiff = Contour(
      Seq(Point(-1e308, 0), Point(1e308, 0), Point(0, 1e100), Point(1e308, 1e308), Point(-1e308, 1e308))
    )
    val extremeHull = extremeDiff.convexHull.points.toSet
    assert(!extremeHull.contains(Point(0, 1e100)), s"interior point should be dropped, got $extremeHull")
    assertEquals(
      extremeHull,
      Set(Point(-1e308, 0), Point(1e308, 0), Point(1e308, 1e308), Point(-1e308, 1e308))
    )

  test("approx simplifies a full pixel chain back to four corners"):
    Using.resource(Managed(blackCanvas())): canvas =>
      fill(canvas.get, boxA)
      val full = canvas.get.findContours(approximation = ContourApproximation.None).head
      assert(full.points.size > 4, s"expected the full chain, got ${full.points.size}")
      assertEquals(full.approx(epsilon = 2.0).points.size, 4)
      rejects("approx epsilon cannot be negative")(full.approx(epsilon = -1))

  test("Mats.blobs matches the findContours bounding boxes, filtered by area and sorted largest first"):
    Using.resource(Managed(blackCanvas())): canvas =>
      fill(canvas.get, boxA)
      fill(canvas.get, boxB)
      fill(canvas.get, Rect(60, 90, 5, 5))
      val minArea = 100
      val expected =
        canvas.get.findContours().map(_.boundingRect).filter(_.area >= minArea).sortBy(-_.area)
      assertEquals(Mats.blobs(canvas.get, minArea), expected)
      assertEquals(expected.size, 2)
