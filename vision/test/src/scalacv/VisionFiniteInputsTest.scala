package scalacv

import scala.util.Using

import scalacv.vision.*

/** Non-finite Double inputs are rejected up front with the offending value in the message, while the finite
  * values accepted before stay accepted.
  */
class VisionFiniteInputsTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private val nonFinite = Seq(Double.PositiveInfinity, Double.NegativeInfinity, Double.NaN)

  private def assertRejected(label: String, value: Double)(body: => Any): Unit =
    val e = intercept[IllegalArgumentException](body)
    assert(e.getMessage.contains(value.toString), s"$label: message should name $value, got ${e.getMessage}")

  private val square = ArucoMarker(1, Seq(Point(10, 10), Point(60, 10), Point(60, 60), Point(10, 60)))
  private val intrinsics = Intrinsics.approx(Size(100, 100))

  test("Ar.estimatePose rejects a non-finite markerLength"):
    for v <- nonFinite do assertRejected("markerLength", v)(Ar.estimatePose(square, v, intrinsics))

  test("marker overlays reject a non-finite axis length or cube size before consuming the image"):
    for v <- nonFinite do
      Using.resource(Image.blank(64, 64)): image =>
        assertRejected("axisLength", v)(image.drawMarkerAxes(intrinsics, 0.1, axisLength = Some(v)))
        assert(!image.mat.empty(), s"a rejected axisLength $v must leave the image usable")
        assertRejected("size", v)(image.drawMarkerCube(intrinsics, 0.1, size = Some(v)))
        assert(!image.mat.empty(), s"a rejected cube size $v must leave the image usable")
    // A finite negative length was accepted before and stays accepted (no marker here, so nothing is drawn).
    Using.resource(Image.blank(64, 64)): image =>
      Using.resource(image.drawMarkerAxes(intrinsics, 0.1, axisLength = Some(-1.0)))(drawn =>
        assertEquals((drawn.width, drawn.height), (64, 64))
      )

  test("ChessboardPattern rejects a non-finite squareSize"):
    for v <- nonFinite do assertRejected("squareSize", v)(ChessboardPattern(9, 6, squareSize = v))
    assertEquals(ChessboardPattern(9, 6, squareSize = 1e300).squareSize, 1e300)

  test("backgroundSubtraction rejects a non-finite varThreshold or learningRate"):
    for v <- nonFinite do
      assertRejected("varThreshold", v)(MotionDetector.backgroundSubtraction(varThreshold = v))
      assertRejected("learningRate", v)(MotionDetector.backgroundSubtraction(learningRate = v))
    MotionDetector.backgroundSubtraction(varThreshold = 0, learningRate = 1).close()

  test("OpticalFlow.goodFeatures rejects a non-finite quality or a non-finite or negative minDistance"):
    val image = Image.blank(32, 32)
    try
      for v <- nonFinite do
        assertRejected("quality", v)(OpticalFlow.goodFeatures(image, quality = v))
        assertRejected("minDistance", v)(OpticalFlow.goodFeatures(image, minDistance = v))
      assertRejected("minDistance", -1.0)(OpticalFlow.goodFeatures(image, minDistance = -1))
      assertEquals(OpticalFlow.goodFeatures(image, minDistance = 0), Seq.empty)
    finally image.close()

  test("OccupancyGrid.isOccupied rejects a NaN threshold but keeps infinite ones"):
    val grid = OccupancyGrid(10, 10, 1.0)
    intercept[IllegalArgumentException](grid.isOccupied(0, 0, Double.NaN))
    assert(grid.isOccupied(0, 0, Double.NegativeInfinity))
    assert(!grid.isOccupied(0, 0, Double.PositiveInfinity))

  test("FaceEmbedding length mismatch names both lengths"):
    val e = intercept[IllegalArgumentException](
      FaceEmbedding(Vector(1f, 0f)).cosineSimilarity(FaceEmbedding(Vector(1f)))
    )
    assert(e.getMessage.contains("got 2 and 1"), e.getMessage)
