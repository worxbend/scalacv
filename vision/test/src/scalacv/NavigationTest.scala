package scalacv

import scala.util.Using

import org.opencv.core.{CvType, Mat}

import scalacv.vision.*

/** The SLAM/navigation front end: optical flow, ORB features, stereo obstacles, and visual odometry — all on
  * synthetic scenes, so no dataset is needed.
  */
class NavigationTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  test("optical flow follows a rigid shift"):
    val base = SyntheticScenes.fourBlocks(0, 0)
    val shifted = SyntheticScenes.fourBlocks(6, 4)
    try
      val features = OpticalFlow.goodFeatures(base)
      assert(features.nonEmpty, "the textured scene should yield trackable corners")
      val kept = OpticalFlow.track(base, shifted, features).filter(_.found)
      assert(kept.nonEmpty, "some points should survive the track")
      val dx = kept.map(_.displacement.x).sum / kept.size
      val dy = kept.map(_.displacement.y).sum / kept.size
      assert(math.abs(dx - 6) < 2.0, s"mean dx should be ~6, was $dx")
      assert(math.abs(dy - 4) < 2.0, s"mean dy should be ~4, was $dy")
    finally
      base.close()
      shifted.close()

  test("ORB features match an image to itself"):
    val img = SyntheticScenes.fourBlocks(0, 0)
    val a = Features.detect(img)
    try
      assert(a.size > 0, "the scene should have ORB features")
      val ms = Features.matches(a, a)
      assert(ms.nonEmpty, "an image should match itself")
      // With cross-check, each descriptor's mutual-best is itself, at distance 0.
      assert(ms.forall(_.distance == 0f), "self-matches should be exact")
      assert(ms.exists(m => m.queryIndex == m.trainIndex), "indices should line up for a self-match")
    finally
      a.close()
      img.close()

  test("obstacle detection reads a near blob off a disparity map"):
    // A disparity map: dark (far) with one bright (near) block.
    val disparity = Image
      .blank(200, 150, Scalar.Black, channels = 1)
      .drawRect(Rect(60, 50, 44, 40), Scalar(210), Thickness.Filled)
    try
      val obstacles = Obstacles.fromDisparity(disparity, minNearness = 0.5, minArea = 200)
      assert(obstacles.nonEmpty, "the near block should be an obstacle")
      val o = obstacles.head
      assert(o.nearness > 0.7, s"the block (210/255) should read as very near, got ${o.nearness}")
      assert(
        o.region.x <= 65 && o.region.x + o.region.width >= 100,
        s"region should cover the block, got ${o.region}"
      )
    finally disparity.close()

  test("stereo disparity returns an 8-bit single-channel map of the pair's size"):
    val left = SyntheticScenes.fourBlocks(0, 0)
    val right = SyntheticScenes.fourBlocks(3, 0) // a horizontal shift, as a stereo baseline would give
    try
      val disp = StereoDepth.disparity(left, right, numDisparities = 32, blockSize = 7)
      try assertEquals((disp.width, disp.height, disp.channels), (220, 180, 1))
      finally disp.close()
    finally
      left.close()
      right.close()

  test("visual odometry needs at least five correspondences"):
    val four = Seq.fill(4)(Point(1, 1))
    assertEquals(
      VisualOdometry.estimate(four, four, Intrinsics(fx = 500, fy = 500, cx = 100, cy = 100)),
      None
    )

  test("visual odometry recovers a sideways camera translation"):
    val focal = 500.0
    val cx = 320.0
    val cy = 240.0
    // World points in front of the camera; project them before and after moving the camera +0.4 along X.
    val world = Seq(
      (-1.0, -1.0, 5.0),
      (1.0, -1.0, 6.0),
      (-1.0, 1.0, 7.0),
      (1.0, 1.0, 5.5),
      (0.0, 0.0, 6.0),
      (0.5, -0.7, 5.2),
      (-0.6, 0.4, 6.5),
      (0.2, 0.8, 5.8)
    )
    def project(p: (Double, Double, Double), camX: Double): Point =
      val (x, y, z) = p
      Point(focal * (x - camX) / z + cx, focal * y / z + cy)
    val from = world.map(project(_, 0.0))
    val to = world.map(project(_, 0.4))
    VisualOdometry.estimate(from, to, Intrinsics(focal, focal, cx, cy)) match
      case None => fail("odometry should recover a motion from eight good correspondences")
      case Some(motion) =>
        // recoverPose returns a UNIT translation direction (monocular scale is unobservable)...
        val mag = math.sqrt(motion.translation.map(v => v * v).sum)
        assert(math.abs(mag - 1.0) < 0.05, s"translation should be a unit direction, magnitude was $mag")
        // The camera moved purely along X, so the direction is (almost) entirely X. Its sign depends on
        // recoverPose's frame convention, so only the axis is asserted.
        assert(
          math.abs(motion.translation(0)) > 0.95,
          s"translation should lie along X, got ${motion.translation}"
        )
        // ...and, since the synthetic motion was a pure translation with no turn, a near-identity rotation.
        val rot = motion.rotation
        assert(
          rot(0)(0) > 0.9 && rot(1)(1) > 0.9 && rot(2)(2) > 0.9,
          s"expected ~no rotation (identity), got $rot"
        )
        assert(motion.inliers > 0, "recoverPose should find inliers")

  test("steer rejects an empty or too-narrow disparity map"):
    val empty = Image.wrap(Managed(org.opencv.core.Mat()))
    try intercept[IllegalArgumentException](Navigator.steer(empty))
    finally empty.close()

    val narrow = Image.blank(2, 12) // width 2 < 3 collapses the thirds into a negative-width band
    try
      val e = intercept[IllegalArgumentException](Navigator.steer(narrow))
      assert(e.getMessage.contains("3 px"), e.getMessage)
    finally narrow.close()

  test("a clear (dark) disparity map suggests going straight"):
    val clear = Image.blank(30, 12)
    try
      val g = Navigator.steer(clear)
      assertEquals(g.steering, Steering.Straight)
      assertEqualsDouble(g.centreNearness, 0.0, 0.001)
      // `centerNearness` is the preferred spelling; `centreNearness` stays as the field for compatibility.
      assertEquals(g.centerNearness, g.centreNearness)
    finally clear.close()

  test("goodFeatures rejects a non-positive maxPoints or quality and accepts the smallest positive ones"):
    Using.resource(SyntheticScenes.fourBlocks(0, 0)): img =>
      intercept[IllegalArgumentException](OpticalFlow.goodFeatures(img, maxPoints = 0)): Unit
      intercept[IllegalArgumentException](OpticalFlow.goodFeatures(img, quality = 0)): Unit
      assertEquals(OpticalFlow.goodFeatures(img, maxPoints = 1).size, 1)

  test("track with no points returns no tracks"):
    Using.resource(SyntheticScenes.fourBlocks(0, 0)): base =>
      Using.resource(SyntheticScenes.fourBlocks(6, 4)): shifted =>
        assertEquals(OpticalFlow.track(base, shifted, Seq.empty), Seq.empty)

  test("track keeps input order and marks a point outside the frame as lost"):
    Using.resource(SyntheticScenes.fourBlocks(0, 0)): base =>
      Using.resource(SyntheticScenes.fourBlocks(6, 4)): shifted =>
        val corner = OpticalFlow.goodFeatures(base).head
        val result = OpticalFlow.track(base, shifted, Seq(corner, Point(-1000, -1000)))
        assertEquals(result.size, 2)
        assertEquals(result(0).from, corner)
        assert(!result(1).found, s"a point far outside the frame cannot be tracked: ${result(1)}")

  test("steerMeasured rejects unordered, non-positive or non-finite thresholds and accepts equal ones"):
    val disparity = Managed.use(Mat.zeros(40, 300, CvType.CV_32FC1))(DisparityMeasurement.fromPixels)
    try
      val rejected = Seq((0.0, 1.0), (5.0, 4.0), (Double.NaN, 4.0))
      for (danger, blocked) <- rejected do
        intercept[IllegalArgumentException](Navigator.steerMeasured(disparity, danger, blocked)): Unit
      Navigator.steerMeasured(disparity, 4.0, 4.0): Unit
    finally disparity.close()
