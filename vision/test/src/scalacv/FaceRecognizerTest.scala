package scalacv

import java.nio.charset.StandardCharsets
import java.nio.file.{FileSystems, Path}

import scala.util.Using

import scalacv.Rejects.rejects
import scalacv.TestEither.{leftOrFail, orFail}
import scalacv.VisionFixtures.embedding
import scalacv.vision.*

/** Face recognition: the embedding metrics and Gallery lookup (no model needed), load-error handling, and a
  * model-gated end-to-end smoke that runs only when SCALACV_SFACE_MODEL points to the SFace ONNX.
  */
class FaceRecognizerTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  test("cosineSimilarity is 1 for identical, 0 for orthogonal, -1 for opposite"):
    assertEqualsDouble(embedding(1, 0, 0).cosineSimilarity(embedding(2, 0, 0)), 1.0, 1e-9)
    assertEqualsDouble(embedding(1, 0).cosineSimilarity(embedding(0, 1)), 0.0, 1e-9)
    assertEqualsDouble(embedding(1, 0).cosineSimilarity(embedding(-1, 0)), -1.0, 1e-9)

  test("l2Distance is 0 for identical and the Euclidean norm otherwise"):
    assertEqualsDouble(embedding(1, 2, 3).l2Distance(embedding(1, 2, 3)), 0.0, 1e-9)
    assertEqualsDouble(embedding(0, 0).l2Distance(embedding(3, 4)), 5.0, 1e-9)

  test("comparing embeddings of different lengths is rejected"):
    intercept[IllegalArgumentException](embedding(1, 2).cosineSimilarity(embedding(1, 2, 3)))

  test("FaceEmbedding rejects non-finite values"):
    for bad <- Seq(Float.NaN, Float.PositiveInfinity, Float.NegativeInfinity) do
      rejects("non-finite")(FaceEmbedding(Vector(bad)))
      rejects("non-finite")(FaceEmbedding(Vector(1f, bad)))

  test("Gallery.identify returns the closest enrolled face above the threshold"):
    val gallery = Gallery.empty
      .enroll("ada", embedding(1, 0, 0))
      .enroll("grace", embedding(0, 1, 0))
    // A probe close to ada.
    gallery.identify(embedding(0.9f, 0.1f, 0f)) match
      case Some(FaceMatch(name, s)) =>
        assertEquals(name, "ada")
        assert(s > 0.9, s"similarity should be high, got $s")
      case None => fail("expected a match")

  test("Gallery.identify returns None for a stranger below the threshold"):
    val gallery = Gallery.empty.enroll("ada", embedding(1, 0, 0))
    assertEquals(gallery.identify(embedding(0, 1, 0)), None) // orthogonal → similarity 0 < 0.363

  test("Gallery is immutable — enroll returns a new gallery"):
    val g0 = Gallery.empty
    val g1 = g0.enroll("ada", embedding(1, 0))
    assertEquals(g0.size, 0)
    assertEquals(g1.size, 1)
    assertEquals(g1.names, Seq("ada"))

  test("the SFace model pins match the published artifact and a fetch-safe mirror"):
    // The mirror host is the whole point: github.com/.../raw serves the 131-byte LFS pointer for .onnx
    // files, so any URL that is not media.githubusercontent.com is a broken download waiting to happen.
    assert(
      FaceRecognizer.ModelUrls.nonEmpty && FaceRecognizer.ModelUrls.forall(
        _.startsWith("https://media.githubusercontent.com/media/opencv/opencv_zoo/")
      ),
      s"every mirror must serve LFS bytes, got ${FaceRecognizer.ModelUrls}"
    )
    assert(FaceRecognizer.ModelUrls.head != FaceRecognizer.ModelUrls.last, "a pinned and a floating URL")
    assertEquals(
      FaceRecognizer.ModelSha256,
      "0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79"
    )
    assertEquals(FaceRecognizer.ModelSizeBytes, 38696353L)
    assertEquals(FaceRecognizer.EmbeddingSize, 128)

  test("the recognizer's face row shares the detector's YuNet layout constants"):
    // faceRow builds Mat(1, FaceDetect.ResultColumns) from box + landmarks + score; if the two files ever
    // disagree about the row format this identity breaks first.
    assertEquals(FaceDetect.ResultColumns, 4 + 2 * FaceDetect.LandmarkCount + 1)
    val face = Face(
      box = Rect(1, 2, 3, 4),
      landmarks = (0 until FaceDetect.LandmarkCount).map(i => Point(i * 2.0, i * 2.0 + 1)),
      score = 0.5f
    )
    Managed.use(FaceRecognizer.faceRow(face)): row =>
      assertEquals((row.rows, row.cols), (1, FaceDetect.ResultColumns))
      val flat = Array.ofDim[Float](FaceDetect.ResultColumns)
      row.get(0, 0, flat)
      assertEquals(flat.take(4).toSeq, Seq(1f, 2f, 3f, 4f))
      assertEquals(flat(4), 0f); assertEquals(flat(5), 1f) // first landmark (x=0, y=1)
      assertEquals(flat.last, 0.5f)

  test("faceRow and embed reject non-finite or oversized Face inputs without Mat leaks"):
    val validLandmarks =
      Seq(Point(135, 140), Point(185, 140), Point(160, 165), Point(140, 190), Point(180, 190))
    val validFace = Face(Rect(90, 90, 140, 140), validLandmarks, 0.9f)
    val badLandmarkPoints = Seq(
      Point(Double.NaN, 0),
      Point(0, Double.PositiveInfinity),
      Point(Double.NegativeInfinity, 0),
      Point(1e300, 0),
      Point(0, -1e300)
    )
    val badLandmarkFaces = badLandmarkPoints.map: p =>
      validFace.copy(landmarks = validLandmarks.updated(2, p)) -> "Float range"
    val badScoreFaces = Seq(Float.NaN, Float.PositiveInfinity, Float.NegativeInfinity).map: s =>
      validFace.copy(score = s) -> s.toString
    val badFaces = badLandmarkFaces ++ badScoreFaces

    for (badFace, fragment) <- badFaces do
      rejects(fragment):
        val mat = FaceRecognizer.faceRow(badFace)
        try mat
        finally mat.release()

    TempDirs.withTempFile("scalacv-sface-relu-", ".onnx", TinyOnnx.relu(Seq(1, 3, 112, 112))): model =>
      Using.Manager { use =>
        val rec = use(FaceRecognizer.load(model.toString).orFail)
        val scene = use(drawFaceScene())
        val addrBefore = scene.mat.dataAddr()
        for (badFace, fragment) <- badFaces do
          rejects(fragment)(rec.embed(scene, badFace))
          assert(!scene.mat.empty(), "rejected embed must leave the scene alive")
          assertEquals(scene.mat.dataAddr(), addrBefore)
      }.get

  test("embed rejects a 1x128 CV_32FC1 feature containing non-finite values as CvError.NativeCall"):
    val validFace = Face(
      Rect(90, 90, 140, 140),
      Seq(Point(135, 140), Point(185, 140), Point(160, 165), Point(140, 190), Point(180, 190)),
      1.0f
    )
    TempDirs.withTempFile("scalacv-sface-nan-", ".onnx", TinyOnnx.sfaceNonFinite): model =>
      Using.Manager { use =>
        val rec = use(FaceRecognizer.load(model.toString).orFail)
        val scene = use(drawFaceScene())
        val addrBefore = scene.mat.dataAddr()
        val e = intercept[CvError.NativeCall](rec.embed(scene, validFace))
        assert(e.getMessage.contains("decoding the FaceRecognizerSF feature"), e.getMessage)
        assert(e.getMessage.contains("non-finite"), e.getMessage)
        assert(e.getMessage.contains("SFace"), e.getMessage)
        assert(!scene.mat.empty() && scene.mat.dataAddr() == addrBefore)
      }.get

  test("load rejects a missing path with a Left, not an exception"):
    FaceRecognizer.load("/no/such/sface.onnx").leftOrFail match
      case _: CvError.LoadFailed => ()
      case other => fail(s"expected LoadFailed, got $other", other)

  test("load from a Path reports a missing model exactly as the String form does"):
    val missing = "/no/such/sface.onnx"
    assertEquals(FaceRecognizer.load(Path.of(missing)).leftOrFail, FaceRecognizer.load(missing).leftOrFail)

  test("load(Path) rejects a non-default filesystem Path without touching host files"):
    TempDirs.withTempFile("scalacv-sface-zip-", ".onnx", "not a model".getBytes(StandardCharsets.UTF_8)):
      hostFile =>
        TempDirs.withTempDirectory("scalacv-sface-zip-dir-"): dir =>
          val zip = dir.resolve("archive.zip")
          Using.resource(FileSystems.newFileSystem(zip, java.util.Map.of("create", "true"))): zipFs =>
            val shadowed = zipFs.getPath(hostFile.toString)
            FaceRecognizer.load(shadowed).leftOrFail match
              case CvError.LoadFailed(resource, details) =>
                assertEquals(resource, shadowed.toString)
                assert(details.contains("jar"), s"expected provider scheme in details: $details")
              case other => fail(s"expected LoadFailed, got $other", other)

  test("load rejects a file that is not an SFace network"):
    TempDirs.withTempFile("scalacv-not-sface", ".onnx", "not a model".getBytes): junk =>
      val notSface = FaceRecognizer.load(junk.toString).leftOrFail
      assert(
        notSface.isInstanceOf[CvError.NativeCall],
        s"the ONNX importer's failure is a NativeCall, got $notSface"
      )

  test("load on an empty file, or a text file masquerading as .onnx, is a Left naming the path"):
    // Pins the null/empty guard the shared ModelLoader added: before it, a factory that returned null for
    // these files would have been wrapped into a Right(null-backed recognizer). Whatever the failure mode —
    // thrown CvException or null return — the caller must get a Left that names the file it blamed.
    val plainText = "this is plain text, not an ONNX model".getBytes(StandardCharsets.UTF_8)
    TempDirs.withTempFile("scalacv-empty", ".onnx"): empty =>
      TempDirs.withTempFile("scalacv-text", ".onnx", plainText): text =>
        Seq(empty, text).foreach: f =>
          FaceRecognizer.load(f.toString) match
            case Left(e) =>
              assert(e.getMessage.contains(f.toString), s"the error must name the path: ${e.getMessage}")
            case Right(r) =>
              r.close()
              fail(s"load accepted $f")

  test("end to end: repeatable embeddings respond to image content (needs SCALACV_SFACE_MODEL)"):
    val model = sys.env.get("SCALACV_SFACE_MODEL")
    assume(model.isDefined, "set SCALACV_SFACE_MODEL to the SFace ONNX to run this test")
    val face = Face(
      Rect(90, 90, 140, 140),
      Seq(Point(135, 140), Point(185, 140), Point(160, 165), Point(140, 190), Point(180, 190)),
      1.0f
    )
    val loaded = FaceRecognizer.load(model.get).orFail
    Using.Manager { use =>
      val recognizer = use(loaded)
      val scene = use(drawFaceScene())
      val repeat = use(drawFaceScene())
      val blank = use(Image.blank(320, 320, Scalar.Black))
      val first = recognizer.embed(scene, face)
      val second = recognizer.embed(repeat, face)
      val different = recognizer.embed(blank, face)
      assertEquals(first.values.size, FaceRecognizer.EmbeddingSize)
      assert(first.values.forall(_.isFinite), "the embedding must contain finite values")
      assertEqualsDouble(first.cosineSimilarity(second), 1.0, 1e-6)
      assert(first.l2Distance(different) > 1e-3, "embedding output must depend on image content")
      assertEqualsDouble(first.cosineSimilarity(recognizer.embed(scene, face)), 1.0, 1e-6)
    }.get

  /** Explicit landmarks keep inference independent of detector availability and synthetic-face recall. */
  private def drawFaceScene(): Image =
    Image
      .blank(320, 320, Scalar(200, 200, 200))
      .paint: m =>
        m.drawCircle(Point(160, 160), 70, Scalar(180, 160, 150), Thickness.Filled)
        m.drawCircle(Point(135, 140), 10, Scalar.Black, Thickness.Filled)
        m.drawCircle(Point(185, 140), 10, Scalar.Black, Thickness.Filled)
        m.drawCircle(Point(160, 165), 8, Scalar(120, 100, 90), Thickness.Filled)
        m.drawLine(Point(140, 190), Point(180, 190), Scalar.Black, Thickness.Stroke(3))
