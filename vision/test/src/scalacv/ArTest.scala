package scalacv

import scalacv.Rejects.rejects
import scalacv.TestEither.orFail
import scalacv.vision.*

/** Marker AR: pose recovery from a synthetic marker view, projection round-trip, and the overlays. */
class ArTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  /** A fronto-parallel view of marker id 7: the tag on a white quiet zone, centred in the frame. */
  private def markerScene(): Image =
    val bordered =
      Aruco
        .generateMarker(ArucoDictionary.Dict4x4_50, id = 7, sizePixels = 200)
        .use(_.border(60, 60, 60, 60, color = Scalar.White))
    Image.wrap(bordered)

  /** What the test's [[ExplodingDistortion]] throws — one instance, so a test can assert on identity and so
    * prove the exception was neither swallowed nor replaced on its way out of the method.
    *
    * `Intrinsics.distCoeffs` is the fourth of the six native acquisitions `Ar.estimatePose` and `Ar.project`
    * each make, and the only documented way it fails is a native allocation failure — `std::bad_alloc`, which
    * the OpenCV bindings hand back as a plain `java.lang.Exception` (see `Cv.attempt`).
    */
  private object Boom extends RuntimeException("simulated native allocation failure in distCoeffs")

  test("Intrinsics.approx centres the principal point and grows f with a narrower FoV"):
    val narrow = Intrinsics.approx(Size(640, 480), horizontalFovDegrees = 30)
    val wide = Intrinsics.approx(Size(640, 480), horizontalFovDegrees = 90)
    assertEquals((narrow.cx, narrow.cy), (320.0, 240.0))
    assert(narrow.fx > wide.fx, "a narrower field of view means a longer focal length")

  test("a fronto-parallel marker recovers an in-plane flip and a positive distance"):
    val scene = markerScene()
    try
      val intr = Intrinsics.approx(scene.size)
      val markers = scene.arMarkers(intr, markerLength = 0.1)
      assertEquals(markers.size, 1)
      val mp = markers.head
      assertEquals(mp.id, 7)
      // OpenCV's marker frame is y-up, the image frame y-down, so a head-on tag comes back as a ~180°
      // flip about an axis in the marker plane — magnitude ~π with a near-zero z (no in-plane spin).
      assert(math.abs(mp.pose.rvec(2)) < 0.1, s"unexpected in-plane spin: rvec=${mp.pose.rvec}")
      assert(mp.distance > 0, s"the marker is in front of the camera, got ${mp.distance}")
      assert(mp.pose.tvec(2) > 0, "z (depth) should be positive")
    finally scene.close()

  test("projecting the marker's own corners reproduces the detected corners"):
    val scene = markerScene()
    try
      val intr = Intrinsics.approx(scene.size)
      val marker = scene.arucoMarkers().head
      val pose = Ar.estimatePose(marker, markerLength = 0.1, intr).orFail("a pose for the marker")
      val h = 0.1 / 2
      val model = Seq(Point3(-h, h, 0), Point3(h, h, 0), Point3(h, -h, 0), Point3(-h, -h, 0))
      val reprojected = Ar.project(model, pose, intr)
      marker.corners
        .zip(reprojected)
        .foreach: (observed, projected) =>
          val err = observed.distanceTo(projected)
          assert(err < 2.0, s"reprojection error $err px too large ($observed vs $projected)")
    finally scene.close()

  test("the cube geometry has eight corners and twelve edges over the marker plane"):
    val corners = Ar.cubeCorners(0.1)
    assertEquals(corners.size, 8)
    assertEquals(Ar.cubeEdges.size, 12)
    assert(corners.take(4).forall(_.z == 0.0), "the base sits on the marker plane")
    assert(corners.drop(4).forall(_.z > 0.0), "the top rises toward the camera")

  /** The uncalibrated camera of the 320x320 marker scene the overlay tests draw on. */
  private val OverlayIntrinsics = Intrinsics.approx(Size(320, 320))

  /** Draws an overlay on a BGR copy of the marker scene and asserts it painted the projected `segment` of
    * `model` (indices into it) and kept the frame size.
    *
    * The generated marker is one channel. Red and green live in later channels, so on that image an overlay
    * writes a zero and a pixel compare cannot see it: the scene is promoted to BGR first. If the copy throws,
    * the scene is released before the failure propagates.
    */
  private def assertOverlayPaints(what: String, model: Seq[Point3], segment: (Int, Int))(
      draw: Image => Image
  ): Unit =
    val scene = markerScene().convert(ColorConversion.GrayToBgr)
    val before = Cleanup.releasingOnFailure(scene.close())(scene.copy)
    try
      val drawn = draw(scene)
      try
        assertEquals((drawn.width, drawn.height), (320, 320))
        val marker = before.arucoMarkers().head
        val pose =
          Ar.estimatePose(marker, markerLength = 0.1, OverlayIntrinsics)
            .orFail(s"the $what scene should solve a pose")
        val projected = Ar.project(model, pose, OverlayIntrinsics)
        val (from, to) = segment
        assertSegmentPainted(before, drawn, projected(from), projected(to), what)
      finally drawn.close()
    finally before.close()

  test("drawMarkerAxes paints the X axis and keeps the frame size"):
    assertOverlayPaints("axis", Seq(Point3(0, 0, 0), Point3(0.05, 0, 0)), (0, 1)):
      _.drawMarkerAxes(OverlayIntrinsics, markerLength = 0.1)

  test("drawMarkerCube paints a vertical edge and keeps the frame size"):
    assertOverlayPaints("cube edge", Ar.cubeCorners(0.1), (0, 4)):
      _.drawMarkerCube(OverlayIntrinsics, markerLength = 0.1)

  /** True when `draw` changed at least one pixel of the projected segment. A no-op draw fails this. */
  private def assertSegmentPainted(before: Image, after: Image, from: Point, to: Point, what: String): Unit =
    val steps = math.max(1, math.hypot(to.x - from.x, to.y - from.y).round.toInt)
    val changed = (0 to steps).exists: step =>
      val t = step.toDouble / steps
      val col = math.round(from.x + (to.x - from.x) * t).toInt
      val row = math.round(from.y + (to.y - from.y) * t).toInt
      row >= 0 && row < before.height && col >= 0 && col < before.width &&
      !before.mat.get(row, col).sameElements(after.mat.get(row, col))
    assert(changed, s"$what did not change any pixel on its projected segment")

  test("estimatePose rejects a marker without four corners"):
    rejects("a marker pose needs four corners, got 1"):
      Ar.estimatePose(ArucoMarker(1, Seq(Point(0, 0))), 0.1, Intrinsics.approx(Size(100, 100)))

  test("a throw part-way through acquisition propagates unchanged and leaves Ar usable"):
    // Both entry points acquire six native objects before they can call OpenCV. They used to be plain vals
    // in front of the try/finally that freed them, so a throw from the fourth left the first three with no
    // owner; each is now held by Managed.use, whose finally frees whatever was acquired before the throw.
    //
    // The freeing itself is not observable from here — those Mats never escape the method, so there is no
    // handle to check dataAddr() on, and this test does pass against the old shape. What it does pin is the
    // half of the contract that is observable and that a botched conversion breaks: the caller's exception
    // arrives unmasked (a release that threw on the way out would replace it, which is how a wrongly nested
    // use block usually shows up) and an aborted call leaves nothing behind that stops the next one.
    val scene = markerScene()
    try
      val intr = Intrinsics.approx(scene.size)
      val coefficients = ExplodingDistortion(_ => Boom)
      val broken = intr.copy(distortion = coefficients)
      coefficients.armed = true
      val marker = scene.arucoMarkers().head
      assert(
        intercept[RuntimeException](Ar.estimatePose(marker, 0.1, broken)) eq Boom,
        "estimatePose must let the original failure through, not one raised while unwinding"
      )
      val pose = Ar.estimatePose(marker, 0.1, intr).orFail("a pose for the marker")
      assert(
        intercept[RuntimeException](Ar.project(Ar.cubeCorners(0.1), pose, broken)) eq Boom,
        "project must let the original failure through, not one raised while unwinding"
      )
      assertEquals(Ar.project(Ar.cubeCorners(0.1), pose, intr).size, 8, "an aborted call wedged the next one")
    finally scene.close()
