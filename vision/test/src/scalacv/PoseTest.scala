package scalacv

import scala.collection.immutable.ArraySeq
import scala.util.Using

import org.opencv.core as cv
import org.opencv.core.{CvType, Mat}

import scalacv.Rejects.rejects
import scalacv.TestEither.orFail
import scalacv.vision.*

/** [[Pose]] estimation: the topologies, the two output-tensor decoders (fed synthetic tensors, so no model
  * file is needed), head pose from face landmarks, and skeleton drawing.
  */
class PoseTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private val FrameWidth = 640
  private val FrameHeight = 480
  private val FrameSize = Size(FrameWidth.toDouble, FrameHeight.toDouble)

  /** Symmetric, frontal landmarks centred on `(cx, cy)`, in Face order: right eye, left eye, nose, right
    * mouth, left mouth.
    */
  private def frontalFace(cx: Double, cy: Double): Face =
    Face(
      box = Rect((cx - 40).toInt, (cy - 40).toInt, 80, 90),
      landmarks = Seq(
        Point(cx - 30, cy - 20),
        Point(cx + 30, cy - 20),
        Point(cx, cy),
        Point(cx - 20, cy + 25),
        Point(cx + 20, cy + 25)
      ),
      score = 0.99f
    )

  test("the built-in topologies have the expected sizes and valid edges"):
    assertEquals(PoseTopology.CocoBody17.size, 17)
    assertEquals(PoseTopology.Hand21.size, 21)
    assertEquals(PoseTopology.Hand21.edges.size, 20) // 5 fingers x (1 base link + 3 joints)
    // the require in PoseTopology already guarantees edge indices are in range for both

  test("PoseTopology construction copies Seq over mutable storage, so a later edit cannot bypass validation"):
    val namesBacking = Array("a", "b")
    val edgesBacking = Array((0, 1))
    val topo = PoseTopology(ArraySeq.unsafeWrapArray(namesBacking), ArraySeq.unsafeWrapArray(edgesBacking))
    namesBacking(0) = "mutated"
    edgesBacking(0) = (0, 99)
    assertEquals(topo.names, Seq("a", "b"))
    assertEquals(topo.edges, Seq((0, 1)))

  test("the public Hand21 index accessors pin MediaPipe's wrist, tip and PIP numbering"):
    val names = PoseTopology.Hand21.names
    assertEquals(PoseTopology.Hand21Wrist, 0)
    assertEquals(names(PoseTopology.Hand21Wrist), "wrist")
    assertEquals(Hand21Finger.values.toSeq.map(PoseTopology.hand21Tip), Seq(4, 8, 12, 16, 20))
    assertEquals(Hand21Finger.values.toSeq.map(PoseTopology.hand21Pip), Seq(2, 6, 10, 14, 18))
    for finger <- Hand21Finger.values do
      assertEquals(names(PoseTopology.hand21Tip(finger)), s"${finger.landmarkName}_tip")
      assertEquals(names(PoseTopology.hand21Pip(finger)), s"${finger.landmarkName}_mcp")

  test("regression decode maps (y, x, score) rows to scaled keypoints"):
    val k = PoseTopology.CocoBody17.size
    // reshape(1, k) is a no-op on a k x 3 CV_32FC1
    Managed.use(Mat(k, 3, CvType.CV_32F)): tensor =>
      val row = Array(0.1f, 0.2f, 0.7f) // y, x, score — same for every keypoint
      for i <- 0 until k do tensor.put(i, 0, row)
      val pose = PoseEstimator.decode(tensor, Size(200, 100), KeypointLayout.Regression)
      assertEquals(pose.keypoints.size, k)
      val nose = pose("nose").orFail("a nose keypoint")
      assertEqualsDouble(nose.point.x, 0.2 * 200, 1e-4) // x from column 1
      assertEqualsDouble(nose.point.y, 0.1 * 100, 1e-4) // y from column 0
      assertEqualsDouble(nose.score.toDouble, 0.7, 1e-6)

  test("regression decode rejects a transposed [3,K] tensor as a caller error naming its shape"):
    val k = PoseTopology.CocoBody17.size
    Managed.use(Mat(3, k, CvType.CV_32F, cv.Scalar.all(0))): transposed =>
      val e = intercept[IllegalArgumentException]:
        PoseEstimator.decode(transposed, Size(100, 80), KeypointLayout.Regression)
      assert(e.getMessage.contains(s"[3,$k]"), e.getMessage)

  test("estimatePose runs blob, forward and decode, and leaves the image readable"):
    val k = PoseTopology.CocoBody17.size
    // A Relu over a [1,1,K,3] input: a grey image resized to 3x K becomes exactly K (y, x, score) rows.
    TempDirs.withTempFile("scalacv-pose-", "relu.onnx", TinyOnnx.relu(Seq(1, 1, k, 3))): model =>
      Dnn
        .fromOnnx(model.toString)
        .orFail
        .use: net =>
          Using.resource(Image.blank(40, 30, Scalar(128), channels = 1)): img =>
            val pose = img.estimatePose(net, Size(3, k.toDouble), KeypointLayout.Regression, swapRB = false)
            assertEquals(pose.keypoints.size, k)
            val nose = pose("nose").orFail("a nose keypoint")
            assertEqualsDouble(nose.score.toDouble, 128.0 / 255, 1e-3)
            assertEqualsDouble(nose.point.x, 128.0 / 255 * 40, 1e-2)
            assertEqualsDouble(nose.point.y, 128.0 / 255 * 30, 1e-2)
            assertEquals((img.width, img.height, img.channels), (40, 30, 1), "the image must stay readable")

  test("heatmap decode picks the arg-max of each keypoint plane"):
    val k = PoseTopology.CocoBody17.size
    val h = 4
    val w = 5
    Managed.use(Mat(Array(1, k, h, w), CvType.CV_32F, cv.Scalar.all(0))): tensor =>
      // k rows x (h*w), shares the tensor's data
      Managed.use(tensor.reshape(1, k)): flat =>
        val plane = Array.ofDim[Float](h * w)
        for c <- 0 until k do
          java.util.Arrays.fill(plane, 0f)
          val py = c % h
          val px = (c * 2) % w
          plane(py * w + px) = 1.0f // a single peak per channel
          flat.put(c, 0, plane)
        val pose = PoseEstimator.decode(tensor, Size(100, 80), KeypointLayout.Heatmap)
        // channel 0: peak at (py=0, px=0) -> (0, 0)
        assertEqualsDouble(pose.keypoints(0).point.x, 0.0, 1e-4)
        assertEqualsDouble(pose.keypoints(0).point.y, 0.0, 1e-4)
        // channel 1: peak at (py=1, px=2) -> (2/5*100, 1/4*80)
        assertEqualsDouble(pose.keypoints(1).point.x, 2.0 / 5 * 100, 1e-4)
        assertEqualsDouble(pose.keypoints(1).point.y, 1.0 / 4 * 80, 1e-4)
        assertEqualsDouble(pose.keypoints(0).score.toDouble, 1.0, 1e-6)

  test("heatmap decode skips a NaN in the first cell instead of sticking at it"):
    val k = PoseTopology.CocoBody17.size
    Managed.use(Mat(Array(1, k, 2, 2), CvType.CV_32F, cv.Scalar.all(0))): tensor =>
      Managed.use(tensor.reshape(1, k)): flat =>
        val plane = Array(Float.NaN, 0.1f, 0.2f, 0.9f)
        for c <- 0 until k do flat.put(c, 0, plane): Unit
        val kp = PoseEstimator.decode(tensor, Size(100, 80), KeypointLayout.Heatmap).keypoints(0)
        assertEqualsDouble(kp.point.x, 50.0, 1e-4) // cell (1, 1) of a 2x2 plane
        assertEqualsDouble(kp.point.y, 40.0, 1e-4)
        assertEqualsDouble(kp.score.toDouble, 0.9, 1e-6)

  test("heatmap decode reports a keypoint-count mismatch as a NativeCall, like its dims check"):
    // A model output with one plane too many for the topology is a malformed model output, the same class of
    // failure the dims check three lines earlier already reports as NativeCall — not a programmer error.
    val k = PoseTopology.CocoBody17.size
    Managed.use(Mat(Array(1, k + 1, 4, 5), CvType.CV_32F, cv.Scalar.all(0))): tensor =>
      val e =
        intercept[CvError.NativeCall](PoseEstimator.decode(tensor, Size(100, 80), KeypointLayout.Heatmap))
      assert(e.getMessage.contains(s"${k + 1} keypoints"), e.getMessage)
      assertEquals(tensor.total(), (k + 1) * 4L * 5, "the rejected tensor is borrowed, not released")

  test("heatmap decode rejects a batch of more than one as a caller error"):
    val k = PoseTopology.CocoBody17.size
    Managed.use(Mat(Array(2, k, 4, 5), CvType.CV_32F, cv.Scalar.all(0))): batch =>
      rejects("batch size must be one")(PoseEstimator.decode(batch, Size(100, 80), KeypointLayout.Heatmap))

  test("decode rejects an empty tensor as a caller error under either layout"):
    Managed.use(Mat()): empty =>
      for layout <- KeypointLayout.values do
        rejects("tensor must be nonempty")(PoseEstimator.decode(empty, Size(100, 80), layout))

  test("heatmap decode still reports a non-4-D tensor as a NativeCall"):
    Managed.use(Mat(4, 5, CvType.CV_32F, cv.Scalar.all(0))): flat =>
      val e = intercept[CvError.NativeCall](PoseEstimator.decode(flat, Size(100, 80), KeypointLayout.Heatmap))
      assert(e.getMessage.contains("4-D"), e.getMessage)
      assert(e.getMessage.contains("2-D output"), e.getMessage)

  test("Pose helpers: lookup, confidence filter, and bone filtering"):
    val topo = PoseTopology(Seq("a", "b", "c"), Seq((0, 1), (1, 2)))
    val pose = Pose(
      Seq(
        Keypoint("a", Point(0, 0), 0.9f),
        Keypoint("b", Point(10, 0), 0.9f),
        Keypoint("c", Point(20, 0), 0.1f) // below threshold
      ),
      topo
    )
    assertEquals(pose("b").map(_.point.x), Some(10.0))
    assertEquals(pose.confident(0.3f).map(_.name), Seq("a", "b"))
    // edge (0,1) survives (both confident); edge (1,2) drops (c is not confident)
    assertEquals(pose.bones(0.3f), Seq((Point(0, 0), Point(10, 0))))
    assertEquals(Pose(pose.keypoints.toList, topo).bones(0.3f), Seq((Point(0, 0), Point(10, 0))))
    rejects("minScore cannot be NaN")(pose.confident(Float.NaN))
    rejects("minScore cannot be NaN")(pose.bones(Float.NaN))

  test("head pose converges on a frontal face and reports it as roughly centred"):
    HeadPose.estimate(frontalFace(FrameWidth / 2.0, FrameHeight / 2.0), FrameSize) match
      case None => fail("solvePnP should converge on a valid frontal face")
      case Some(hp) =>
        assert(hp.yaw.isFinite && hp.pitch.isFinite && hp.roll.isFinite, s"angles must be finite: $hp")
        assert(math.abs(hp.roll) < 20, s"a symmetric frontal face should have little roll, got $hp")
        assert(math.abs(hp.yaw) < 20, s"a symmetric frontal face should have little yaw, got $hp")

  test("HeadPose.estimate(face, imageSize) uses the one uncalibrated guess — Intrinsics.approx's focal"):
    val cx = FrameWidth / 2.0
    val cy = FrameHeight / 2.0
    // Asymmetric (turned head) so the focal length materially moves the reported angles.
    val face = Face(
      box = Rect((cx - 40).toInt, (cy - 40).toInt, 80, 90),
      landmarks = Seq(
        Point(cx - 25, cy - 22),
        Point(cx + 30, cy - 20),
        Point(cx - 5, cy),
        Point(cx - 18, cy + 25),
        Point(cx + 20, cy + 25)
      ),
      score = 0.99f
    )
    val size = FrameSize
    (HeadPose.estimate(face, size), HeadPose.estimate(face, Intrinsics.approx(size))) match
      case (Some(viaSize), Some(viaApprox)) =>
        assertEqualsDouble(viaSize.yaw, viaApprox.yaw, 1e-9)
        assertEqualsDouble(viaSize.pitch, viaApprox.pitch, 1e-9)
        assertEqualsDouble(viaSize.roll, viaApprox.roll, 1e-9)
        HeadPose.estimate(frontalFace(cx, cy), size) match
          case Some(front) =>
            assert(
              math.abs(viaSize.yaw - front.yaw) > 20,
              s"turned yaw ${viaSize.yaw} should differ from frontal yaw ${front.yaw} by more than 20 degrees"
            )
          case None => fail("solvePnP should converge on the frontal face too")
      case other => fail(s"both estimates should converge on a valid face, got $other")

  test("head pose is None for collapsed landmarks"):
    val centre = Point(FrameWidth / 2.0, FrameHeight / 2.0)
    val collapsed =
      frontalFace(centre.x, centre.y).copy(landmarks = Seq.fill(FaceDetect.LandmarkCount)(centre))
    assertEquals(HeadPose.estimate(collapsed, FrameSize), None)

  test("head pose is None for NaN landmarks"):
    val face = frontalFace(FrameWidth / 2.0, FrameHeight / 2.0)
    val nan = face.copy(landmarks = face.landmarks.updated(2, Point(Double.NaN, Double.NaN)))
    assertEquals(HeadPose.estimate(nan, FrameSize), None)

  test("a pose cannot be built with fewer keypoints than its topology names"):
    // The failure this prevents is not "a confusing value" but an IndexOutOfBoundsException thrown later,
    // from `bones` or from GestureRecognizer, both of which index keypoints by a topology-derived index.
    val topo = PoseTopology(Seq("a", "b", "c"), Seq((0, 1), (1, 2)))
    val tooFew = intercept[IllegalArgumentException](Pose(Seq(Keypoint("a", Point(0, 0), 0.9f)), topo))
    assert(tooFew.getMessage.contains("one keypoint per topology entry"), tooFew.getMessage)
    val tooMany = intercept[IllegalArgumentException]:
      Pose(Seq.tabulate(4)(i => Keypoint(s"k$i", Point(0, 0), 0.9f)), topo)
    assert(tooMany.getMessage.contains("one keypoint per topology entry"), tooMany.getMessage)

  test("drawSkeleton paints the bone and confident joints and leaves the rest of the canvas alone"):
    val pose = Pose(
      Seq(
        Keypoint("a", Point(10, 10), 0.9f),
        Keypoint("b", Point(40, 40), 0.9f),
        Keypoint("c", Point(70, 10), 0.1f) // below the default minScore: no dot
      ),
      PoseTopology(Seq("a", "b", "c"), Seq((0, 1)))
    )
    Using.resource(Image.blank(80, 80)): blank =>
      val boneBefore = blank.mat.get(25, 25)
      val offBefore = blank.mat.get(5, 70)
      val lowScoreBefore = blank.mat.get(10, 70)
      Using.resource(blank.drawSkeleton(pose, jointColor = Scalar.Red)): drawn =>
        val boneAfter = drawn.mat.get(25, 25)
        val offAfter = drawn.mat.get(5, 70)
        assert(!boneBefore.sameElements(boneAfter), s"bone pixel (25, 25) stayed ${boneBefore.mkString(",")}")
        assert(offBefore.sameElements(offAfter), s"off-skeleton pixel changed to ${offAfter.mkString(",")}")
        val lowScoreAfter = drawn.mat.get(10, 70)
        assert(
          lowScoreBefore.sameElements(lowScoreAfter),
          s"low-score joint got a dot: ${lowScoreAfter.mkString(",")}"
        )
        assertEquals(drawn.mat.get(10, 10).toSeq, Seq(0.0, 0.0, 255.0), "a confident joint is jointColor")

  test("drawSkeleton rejects Float.NaN minScore without consuming or releasing the receiver image"):
    val pose = Pose(
      Seq(
        Keypoint("a", Point(10, 10), 0.9f),
        Keypoint("b", Point(40, 40), 0.9f)
      ),
      PoseTopology(Seq("a", "b"), Seq((0, 1)))
    )
    Using.resource(Image.blank(80, 80)): img =>
      rejects("minScore cannot be NaN")(img.drawSkeleton(pose, minScore = Float.NaN))
      assert(!img.mat.empty(), "rejected drawSkeleton must leave the receiver image alive")
      assertEquals((img.width, img.height, img.channels), (80, 80, 3))
