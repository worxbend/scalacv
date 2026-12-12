package scalacv

import java.lang.ref.{Reference, ReferenceQueue, WeakReference}
import java.nio.charset.StandardCharsets
import java.nio.file.{FileSystems, Files, Path}
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

import scala.util.Using

import org.opencv.core.{Core, CvType, Mat, Point as CvPoint, Scalar as CvScalar, Size as CvSize}
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.FaceDetectorYN

import scalacv.Rejects.rejects
import scalacv.TestEither.{leftOrFail, orFail}
import scalacv.vision.*

/** Where the features of `FaceDetectTest.synthFace` were actually drawn, so the assertions can compare
  * YuNet's landmarks against ground truth instead of against themselves. Without this, a decode that read the
  * 15 columns in the wrong order would still "pass".
  */
private final case class FaceTruth(
    center: Point,
    halfWidth: Double,
    halfHeight: Double,
    rightEye: Point,
    leftEye: Point,
    nose: Point,
    mouthLeft: Point,
    mouthRight: Point
)

/** YuNet face detection.
  *
  * The fixture is drawn here, pixel by pixel — there is no image file in this repo and none may be added by
  * design. That turns out to be the *stronger* test: because the test knows where it put the eyes, the nose
  * and the mouth, it can assert that OpenCV's five landmarks land on them, which is precisely the assertion a
  * mis-indexed 15-column decode fails.
  *
  * Everything that needs the model needs the network the first time it runs, so those tests `assume`-skip
  * rather than fail when it is not reachable. The model is cached in the user cache directory and reused.
  */
class FaceDetectTest extends SuiteTempDirectories:

  override def beforeAll(): Unit = OpenCv.load()

  private val modelCacheDir: Path = Path.of(System.getProperty("user.home"), ".cache", "scalacv-models")

  private lazy val model: Either[CvError, Path] = Models.fetchCached(FaceDetect.modelSpec, modelCacheDir)

  /** The model path, or a skip carrying the reason the download failed. CI sets `SCALACV_REQUIRE_MODELS=1`,
    * and there an unobtainable model is a failure, not a skip: a silently skipped detector suite would turn a
    * broken mirror into a green build.
    */
  private def modelPath: String =
    if !sys.env.get("SCALACV_REQUIRE_MODELS").contains("1") then
      val reason = model.fold(_.getMessage, _ => "")
      assume(model.isRight, s"skipped: the YuNet model could not be obtained (no network?): $reason")
    model.orFail.toString

  /** Draws a frontal face big enough for YuNet to find, and reports where every feature went.
    *
    * A bare skin-coloured ellipse is *not* detected (measured) — the model wants eyes, brows, a nose shadow
    * and a mouth, and it wants them slightly blurred rather than as hard vector edges.
    */
  private def withFace[A](w: Int, h: Int)(f: (Mat, FaceTruth) => A): A =
    val m = Mat(h, w, CvType.CV_8UC3, CvScalar(210, 215, 220))
    try
      val cx = w / 2.0
      val cy = h / 2.0
      val fw = w * 0.22
      val fh = h * 0.30
      val skin = CvScalar(150, 190, 220)
      val dark = CvScalar(40, 45, 55)

      def ell(x: Double, y: Double, rx: Double, ry: Double, c: CvScalar): Unit =
        Imgproc.ellipse(m, CvPoint(x, y), CvSize(rx, ry), 0, 0, 360, c, -1, Imgproc.LINE_AA, 0)

      def arc(x: Double, y: Double, rx: Double, ry: Double, a0: Int, a1: Int, c: CvScalar, t: Int): Unit =
        Imgproc.ellipse(m, CvPoint(x, y), CvSize(rx, ry), 0, a0, a1, c, t, Imgproc.LINE_AA, 0)

      // Hair first, face over it: that leaves a curved hairline rather than a floating ellipse.
      ell(cx, cy - fh * 0.25, fw * 1.12, fh * 0.95, CvScalar(30, 35, 45))
      ell(cx, cy, fw, fh, skin)

      val eyeY = cy - fh * 0.18
      val eyeDx = fw * 0.40
      val eyeR = fw * 0.20
      val browThickness = math.max(2, (fw * 0.08).toInt)
      for sx <- List(-1.0, 1.0) do
        ell(cx + sx * eyeDx, eyeY, eyeR, eyeR * 0.55, CvScalar(245, 245, 245)) // sclera
        ell(cx + sx * eyeDx, eyeY, eyeR * 0.42, eyeR * 0.42, dark) // iris
        arc(cx + sx * eyeDx, eyeY - eyeR * 0.9, eyeR * 1.1, eyeR * 0.5, 200, 340, dark, browThickness) // brow

      val noseY = cy + fh * 0.12
      val mouthY = cy + fh * 0.42
      val mouthDx = fw * 0.42
      ell(cx, noseY, fw * 0.16, fh * 0.16, CvScalar(120, 160, 195))
      arc(cx, mouthY, mouthDx, fh * 0.14, 0, 180, CvScalar(90, 90, 160), -1)

      Imgproc.GaussianBlur(m, m, CvSize(5, 5), 0)
      val truth = FaceTruth(
        center = Point(cx, cy),
        halfWidth = fw,
        halfHeight = fh,
        // The subject's right eye is the one on the left of the image, which is the order YuNet reports.
        rightEye = Point(cx - eyeDx, eyeY),
        leftEye = Point(cx + eyeDx, eyeY),
        nose = Point(cx, noseY),
        mouthRight = Point(cx - mouthDx, mouthY),
        mouthLeft = Point(cx + mouthDx, mouthY)
      )
      f(m, truth)
    finally m.release()

  /** Builds a detector, fails the test if it cannot be built, and always releases it. */
  private def withDetector[A](scoreThreshold: Float = 0.5f)(f: FaceDetectorYN => A): A =
    FaceDetect.create(modelPath, Size(320, 320), scoreThreshold).orFail.use(f)

  private def near(actual: Point, expected: Point, tolerance: Double, what: String): Unit =
    val d = actual.distanceTo(expected)
    assert(d <= tolerance, s"$what: expected around $expected, got $actual (off by ${d.round}px)")

  private def sha256(p: Path): String =
    MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)).map(b => f"$b%02x").mkString

  // ---------------------------------------------------------------- create

  test("create on a path with no file is a Left, not a detector that silently finds nothing"):
    val missing = suiteTempDirectory("scalacv-yunet-missing-").resolve("definitely-not-here.onnx").toString
    FaceDetect.create(missing, Size(320, 320)) match
      case Left(CvError.LoadFailed(resource, _)) => assertEquals(resource, missing)
      case Left(e) => fail(s"wrong error for a missing model: $e", e)
      case Right(d) =>
        d.release()
        fail("create accepted a model path that does not exist")

  test("create from a Path reports a missing model exactly as the String form does"):
    val missing = suiteTempDirectory("scalacv-yunet-missing-").resolve("definitely-not-here.onnx")
    val fromString = FaceDetect.create(missing.toString, Size(320, 320))
    assertEquals(FaceDetect.create(missing, Size(320, 320)), fromString)
    assertEquals(FaceDetect.create(missing, Size(320, 320), 0.9f, 0.3f), fromString)

  test("create from a Path applies the same preconditions as the String form"):
    val ignored = Path.of("ignored.onnx")
    rejects("got 0x320 after truncation")(FaceDetect.create(ignored, Size(0, 320)))
    rejects("scoreThreshold is a confidence in [0, 1], was 1.5")(
      FaceDetect.create(ignored, Size(320, 320), 1.5f, 0.3f)
    )
    rejects("nmsThreshold is an IoU in [0, 1], was -0.1")(
      FaceDetect.create(ignored, Size(320, 320), 0.9f, -0.1f)
    )

  test("create(Path, ...) rejects a non-default filesystem Path after parameter preconditions"):
    val dir = suiteTempDirectory("scalacv-yunet-zip-")
    val hostFile = dir.resolve("fake.onnx")
    Files.write(hostFile, "this is not a protobuf".getBytes(StandardCharsets.UTF_8))
    val zip = dir.resolve("archive.zip")
    Using.resource(FileSystems.newFileSystem(zip, java.util.Map.of("create", "true"))): zipFs =>
      val shadowed = zipFs.getPath(hostFile.toString)
      for err <- Seq(
          FaceDetect.create(shadowed, Size(320, 320)).leftOrFail,
          FaceDetect.create(shadowed, Size(320, 320), 0.9f, 0.3f).leftOrFail
        )
      do
        err match
          case CvError.LoadFailed(resource, details) =>
            assertEquals(resource, shadowed.toString)
            assert(details.contains("jar"), s"expected provider scheme in details: $details")
          case other => fail(s"expected LoadFailed, got $other", other)

      // Parameter preconditions still fire before filesystem validation.
      rejects("got 0x320 after truncation")(FaceDetect.create(shadowed, Size(0, 320)))
      rejects("scoreThreshold is a confidence in [0, 1], was 1.5")(
        FaceDetect.create(shadowed, Size(320, 320), 1.5f, 0.3f)
      )
      rejects("nmsThreshold is an IoU in [0, 1], was -0.1")(
        FaceDetect.create(shadowed, Size(320, 320), 0.9f, -0.1f)
      )

  test("create from a Path builds a working detector from the downloaded model"):
    FaceDetect.create(Path.of(modelPath), Size(320, 320)).orFail.use(detector => assert(detector != null))

  test("create on a file that is not an ONNX network is a Left"):
    val notANetwork = "this is not a protobuf".getBytes("UTF-8")
    TempDirs.withTempFile("scalacv-not-a-model-", ".onnx", notANetwork): junk =>
      FaceDetect.create(junk.toString, Size(320, 320)) match
        case Left(_) => ()
        case Right(d) =>
          d.release()
          fail("create accepted a file that is not a network")

  test("create rejects a degenerate input size and out-of-range thresholds"):
    rejects("got 0x320 after truncation")(FaceDetect.create("ignored.onnx", Size(0, 320)))
    rejects("Int.MaxValue")(FaceDetect.create("ignored.onnx", Size(Int.MaxValue.toDouble + 1, 320)))
    rejects("scoreThreshold is a confidence in [0, 1], was 1.5")(
      FaceDetect.create("ignored.onnx", Size(320, 320), scoreThreshold = 1.5f)
    )
    rejects("nmsThreshold is an IoU in [0, 1], was -0.1")(
      FaceDetect.create("ignored.onnx", Size(320, 320), nmsThreshold = -0.1f)
    )

  test("create rejects an input size that truncates to zero before loading the model"):
    // No model and no network: the precondition must fire before the path is even looked at. Size(0.5, 0.5)
    // is positive as Doubles but 0x0 once OpenCV truncates it.
    rejects("0x0")(FaceDetect.create("/nonexistent.onnx", Size(0.5, 0.5)))

  // ---------------------------------------------------------------- detect

  test("a drawn face is found, and all 15 columns decode to the features that were drawn"):
    withDetector() { det =>
      withFace(320, 320): (image, truth) =>
        val faces = FaceDetect.detect(det, image)
        assertEquals(faces.size, 1, s"expected exactly one face, got $faces")
        val face = faces.head

        // Columns 0..3 — the box. It has to sit on the head, not somewhere else in a 320x320 frame.
        val boxCentre = Point(face.box.x + face.box.width / 2.0, face.box.y + face.box.height / 2.0)
        near(boxCentre, truth.center, 40, "box centre")
        assert(
          face.box.width > truth.halfWidth && face.box.width < truth.halfWidth * 4,
          s"box width ${face.box.width} is nothing like the drawn face (half-width ${truth.halfWidth})"
        )

        // Columns 4..13 — the five landmarks, in YuNet's documented order. The tolerance is under half
        // the face's half-width: loose enough for a regressor on a cartoon, far tighter than the gap
        // between any two of these features, so no permutation of the pairs passes.
        val tolerance = truth.halfWidth * 0.4
        assertEquals(face.landmarks.size, 5)
        near(face.rightEye, truth.rightEye, tolerance, "right eye (image-left)")
        near(face.leftEye, truth.leftEye, tolerance, "left eye (image-right)")
        near(face.noseTip, truth.nose, tolerance, "nose tip")
        near(face.rightMouthCorner, truth.mouthRight, tolerance, "right mouth corner")
        near(face.leftMouthCorner, truth.mouthLeft, tolerance, "left mouth corner")

        // The relations that hold at any tolerance, and that a transposed or shifted decode breaks.
        assert(face.rightEye.x < face.leftEye.x, s"eyes are swapped: ${face.landmarks}")
        assert(face.rightEye.y < face.noseTip.y, s"the eyes are not above the nose: ${face.landmarks}")
        assert(
          face.noseTip.y < face.rightMouthCorner.y,
          s"the nose is not above the mouth: ${face.landmarks}"
        )
        assert(
          face.rightMouthCorner.x < face.leftMouthCorner.x,
          s"mouth corners are swapped: ${face.landmarks}"
        )

        // Column 14 — the score. Not a landmark coordinate, which is what an off-by-one puts here.
        assert(face.score > 0.5f && face.score <= 1.0f, s"score outside (0.5, 1]: ${face.score}")
    }

  test("one detector handles frames of a size it was never constructed with"):
    // Constructed for 320x320, then fed 240x240 and 400x400. Without the per-frame setInputSize inside
    // detect, OpenCV's CV_CheckEQ throws a CvException on the very first of these.
    withDetector() { det =>
      for size <- List(240, 400) do
        withFace(size, size): (image, truth) =>
          val faces = FaceDetect.detect(det, image)
          assertEquals(faces.size, 1, s"expected one face in a ${size}x$size frame, got $faces")
          near(faces.head.noseTip, truth.nose, truth.halfWidth * 0.5, s"nose tip at ${size}x$size")
    }

  test("an image with no face yields no faces — the 0x0 result Mat is not decoded as garbage"):
    withDetector() { det =>
      Managed.use(Mat(320, 320, CvType.CV_8UC3, CvScalar(200, 200, 200))): blank =>
        assertEquals(FaceDetect.detect(det, blank), Seq.empty)
      // Noise too, so "no faces" is not merely "no gradients anywhere".
      Managed.use(Mat(320, 320, CvType.CV_8UC3)): noise =>
        Core.setRNGSeed(1234) // a fixed seed, so a failure reproduces on the same noise
        Core.randu(noise, 0, 255)
        assertEquals(FaceDetect.detect(det, noise), Seq.empty)
    }

  test("markFaces on no faces is a no-op that still yields a writable image"):
    Using.resource(Image.blank(160, 120, Scalar(200, 200, 200)).markFaces(Seq.empty)): annotated =>
      assertEquals(annotated.width, 160)
      annotated.bytes(".png").orFail
      ()

  test("scoreThreshold reaches the detector"):
    // The drawn face scores ~0.89, so it survives 0.5 (asserted above) and must not survive 0.99. Were
    // the threshold dropped on the floor between here and the constructor, both would report a face.
    withDetector(scoreThreshold = 0.99f) { det =>
      withFace(320, 320)((image, _) => assertEquals(FaceDetect.detect(det, image), Seq.empty))
    }

  test("detect rejects inputs YuNet cannot take, before they reach the DNN module"):
    withDetector() { det =>
      Managed.use(Mat()): empty =>
        rejects("FaceDetect.detect needs a non-empty image")(FaceDetect.detect(det, empty))
      Managed.use(Mat(320, 320, CvType.CV_8UC1, CvScalar(0))): gray =>
        rejects("needs an 8-bit 3-channel BGR image, got CV_8UC1")(FaceDetect.detect(det, gray))
      Managed.use(Mat(320, 320, CvType.CV_32FC3, CvScalar(0, 0, 0))): float =>
        rejects("needs an 8-bit 3-channel BGR image, got CV_32FC3")(FaceDetect.detect(det, float))
    }

  test("a Face always carries exactly five landmarks, in a fixed order"):
    rejects("a YuNet face has exactly 5 landmarks, got 1")(Face(Rect(0, 0, 10, 10), Seq(Point(1, 1)), 0.9f))
    val ok = Face(Rect(0, 0, 10, 10), (1 to 5).map(i => Point(i.toDouble, i.toDouble)), 0.9f)
    assertEquals(ok.landmarks.size, FaceDetect.LandmarkCount)
    assertEquals(ok.rightEye, Point(1, 1))
    assertEquals(ok.leftEye, Point(2, 2))
    assertEquals(ok.noseTip, Point(3, 3))
    assertEquals(ok.rightMouthCorner, Point(4, 4))
    assertEquals(ok.leftMouthCorner, Point(5, 5))

  private def releaseAndTrackDetector(
      path: String,
      queue: ReferenceQueue[FaceDetectorYN]
  ): WeakReference[FaceDetectorYN] =
    val managed = FaceDetect.create(path, Size(320, 320)).orFail
    val detector = managed.get
    val ref = new WeakReference(detector, queue)
    managed.release()
    assertEquals(detector.getNativeObjAddr, 0L, "release must zero nativeObj so finalize() deletes nullptr")
    ref

  test("released detectors survive garbage collection"):
    // The binding's finalize() calls delete(nativeObj) too, so a detector we have already freed is a
    // double free waiting for the collector — and a double free here is a SIGSEGV on the Finalizer
    // thread, which takes the whole JVM down rather than failing a test. That is what this run looked
    // like before FaceDetect's Releasable zeroed nativeObj first, so: build a batch, free them, and
    // observe their WeakReferences enqueued while running finalizers with the process still standing.
    val path = modelPath
    val queue = new ReferenceQueue[FaceDetectorYN]
    val refs = (1 to 16).map(_ => releaseAndTrackDetector(path, queue))
    var collected = 0
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L)
    while collected < refs.size && System.nanoTime() < deadline do
      System.gc()
      System.runFinalization()
      while collected < refs.size && queue.poll() != null do collected += 1
      if collected < refs.size && queue.remove(50L) != null then
        collected += 1
        while collected < refs.size && queue.poll() != null do collected += 1
    System.runFinalization()
    Reference.reachabilityFence(refs)
    assertEquals(collected, refs.size, s"expected GC to enqueue all ${refs.size} released detectors")
    // Still alive, and OpenCV is still usable afterwards.
    withDetector() { det =>
      withFace(320, 320)((image, _) => assertEquals(FaceDetect.detect(det, image).size, 1))
    }

  // ---------------------------------------------------------------- downloadModel

  test("downloadModel returns a file whose size and SHA-256 are the pinned ones"):
    val path = Path.of(modelPath)
    assertEquals(path.getFileName.toString, FaceDetect.ModelFileName)
    assertEquals(Files.size(path), FaceDetect.ModelSizeBytes)
    assertEquals(sha256(path), FaceDetect.ModelSha256)

  test("downloadModel replaces a corrupt cached model instead of handing it back"):
    val ok = modelPath // skips the test when there is no network, and warms the cache
    assert(ok.nonEmpty)
    TempDirs.withTempDirectory("scalacv-yunet-corrupt-"): dir =>
      val target = dir.resolve(FaceDetect.ModelFileName)
      // Exactly the right length, wrong bytes: a size check on its own accepts this file.
      Files.write(target, Array.fill(FaceDetect.ModelSizeBytes.toInt)(0x41.toByte)): Unit
      val p = FaceDetect.downloadModel(dir).orFail
      assertEquals(p, target)
      assertEquals(sha256(p), FaceDetect.ModelSha256, "the corrupt cached file was returned as-is")

  test("every mirror URL is an LFS media URL, not a raw one that serves a 131-byte pointer"):
    assert(FaceDetect.ModelUrls.nonEmpty)
    FaceDetect.ModelUrls.foreach: url =>
      assert(url.startsWith("https://"), s"not https: $url")
      assert(!url.contains("raw.githubusercontent.com"), s"raw. serves the LFS pointer, not the model: $url")
      assert(url.endsWith(FaceDetect.ModelFileName), s"does not point at the model file: $url")
