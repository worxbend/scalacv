package scalacv

/** The shared `solvePnP` ceremony's own contract: the size precondition, the well-posedness gate that answers
  * `Right(None)` before any native call, and a clean solve on a synthetic square. The callers (marker pose,
  * head pose, localization) are covered in the vision module.
  */
class PnpTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private val intrinsics = Intrinsics(fx = 500, fy = 500, cx = 320, cy = 240)
  private val Distance = 5.0

  /** A unit square in the z = 0 plane, centred on the optical axis. */
  private val square =
    Seq(Point3(-0.5, 0.5, 0), Point3(0.5, 0.5, 0), Point3(0.5, -0.5, 0), Point3(-0.5, -0.5, 0))

  /** Where a pinhole camera `Distance` units in front of the square, looking straight at it, sees `p`. */
  private def project(p: Point3): Point =
    Point(intrinsics.cx + intrinsics.fx * p.x / Distance, intrinsics.cy + intrinsics.fy * p.y / Distance)

  /** Solves and decodes the translation, which is all these tests need from the pose. */
  private def translation(
      objectPoints: Seq[Point3],
      imagePoints: Seq[Point],
      solver: PnpSolver = PnpSolver.Iterative
  ): Either[CvError, Option[Seq[Double]]] =
    Pnp.solve(objectPoints, imagePoints, intrinsics, solver)((_, _, tvec) => Mats.readColumn(tvec, 3))

  test("solve rejects a different number of object and image points"):
    val e = intercept[IllegalArgumentException](translation(square, square.take(3).map(project)))
    assert(e.getMessage.contains("one image point per object point"), e.getMessage)

  test("a square seen head-on solves to a pose the square's distance in front of the camera"):
    translation(square, square.map(project)) match
      case Right(Some(t)) =>
        assertEqualsDouble(t(0), 0.0, 1e-3)
        assertEqualsDouble(t(1), 0.0, 1e-3)
        assertEqualsDouble(t(2), Distance, 1e-3)
      case other => fail(s"expected a pose, got $other")

  test("duplicated correspondences are declined as ill-posed rather than solved"):
    val duplicated = Seq(square(0), square(0), square(1), square(2))
    assertEquals(translation(duplicated, duplicated.map(project)), Right(None))

  test("a NaN coordinate is declined as ill-posed rather than handed to native code"):
    val pixels = square.map(project).updated(1, Point(Double.NaN, 240))
    assertEquals(translation(square, pixels), Right(None))

  test("three points are too few for EPnP and are declined"):
    val three = square.take(3)
    assertEquals(translation(three, three.map(project), PnpSolver.EPnP), Right(None))
