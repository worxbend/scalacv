package scalacv

import java.io.{File, IOException, InterruptedIOException}
import java.lang.reflect.InvocationTargetException
import java.nio.channels.ClosedByInterruptException
import java.nio.charset.StandardCharsets
import java.nio.file.FileSystems

import scala.util.Using

import org.opencv.core.{CvType, Mat, Point as CvPoint, Scalar as CvScalar, Size as CvSize}
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.CascadeClassifier

import scalacv.Rejects.rejects
import scalacv.TestEither.{leftOrFail, orFail}
import scalacv.TestPlatform.cascadesShipped
import scalacv.vision.*
import scalacv.vision.Cascades.given

/** The point of this suite is the *loud* failure.
  *
  * `new CascadeClassifier("/does/not/exist.xml")` succeeds. It returns an object that detects nothing, on
  * every frame, forever — a bug that looks exactly like "the camera saw no faces". Every assertion about a
  * `Left` below is guarding against that silence, not against an exception.
  */
class CascadesTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  test("resolve extracts a real, readable file"):
    assume(cascadesShipped, "this platform ships no Haar cascades")
    val f = Cascades.resolve(CascadeName.FrontalFaceAlt).orFail
    assert(f.isFile, s"$f should be a file")
    assert(f.canRead, s"$f should be readable")
    assert(f.length > 100_000L, s"$f is suspiciously small: ${f.length} bytes")

  test("resolve is stable across calls — javacpp caches the extraction"):
    assume(cascadesShipped, "this platform ships no Haar cascades")
    val a = Cascades.resolve(CascadeName.Eye).orFail
    val b = Cascades.resolve(CascadeName.Eye).orFail
    assertEquals(a.getAbsolutePath, b.getAbsolutePath)

  test("every CascadeName names a file that is actually in the jar"):
    // This is the whole value of the typed name: if a filename is wrong, it is wrong here and not in
    // production as a detector that silently never fires.
    assume(cascadesShipped, "this platform ships no Haar cascades")
    val missing = CascadeName.values.toList.filter(n => Cascades.resolve(n).isLeft)
    assertEquals(missing, Nil, s"unresolvable cascades: ${missing.map(_.fileName)}")

  test("resolve on Windows explains that the jar ships none"):
    assume(!cascadesShipped, "this platform does ship Haar cascades")
    val e = Cascades.resolve(CascadeName.FrontalFaceAlt).leftOrFail
    assert(e.getMessage.contains("no Haar cascades"), e.getMessage)

  test("load yields a non-empty classifier"):
    assume(cascadesShipped, "this platform ships no Haar cascades")
    val m = Cascades.load(CascadeName.FrontalFaceAlt).orFail
    m.use: c =>
      assert(!c.empty(), "a loaded frontal-face cascade must not be empty")
      assert(c.getOriginalWindowSize.width > 0)
    assert(m.isReleased)

  test("loadFrom a path that does not exist is a Left, not a silent empty classifier"):
    Cascades.loadFrom("/does/not/exist.xml").leftOrFail match
      case CvError.LoadFailed(resource, _) => assertEquals(resource, "/does/not/exist.xml")
      case other => fail(s"expected LoadFailed, got $other", other)

  test("load on a name the platform jar does not ship is a Left, never a silent empty classifier"):
    // The typed-name equivalent of the missing-path guard above: resolve fails for every name where the
    // classifier jar ships no cascades, and load must surface that as a Left rather than an empty
    // classifier. Only Windows exercises it — everywhere else every CascadeName resolves.
    assume(!cascadesShipped, "this platform ships the cascades, so no name is missing")
    CascadeName.values.foreach: n =>
      Cascades.load(n).leftOrFail match
        case e: CvError.LoadFailed =>
          assert(e.getMessage.contains(n.fileName), e.getMessage)
        case other => fail(s"${n.fileName}: expected a LoadFailed, got $other", other)

  test("loadFrom a file that is not a cascade is a Left"):
    val notACascade = "this is not a cascade\n".getBytes(StandardCharsets.UTF_8)
    TempDirs.withTempFile("scalacv-not-a-cascade", ".xml", notACascade): junk =>
      val malformed = Cascades.loadFrom(junk).leftOrFail
      assert(
        malformed.isInstanceOf[CvError.NativeCall],
        s"a malformed cascade XML must not load, got $malformed"
      )

  test("loadFrom(Path) rejects a non-default filesystem Path without touching host files"):
    val notACascade = "this is not a cascade\n".getBytes(StandardCharsets.UTF_8)
    TempDirs.withTempFile("scalacv-cascade-zip-", ".xml", notACascade): hostFile =>
      TempDirs.withTempDirectory("scalacv-cascade-zip-dir-"): dir =>
        val zip = dir.resolve("archive.zip")
        Using.resource(FileSystems.newFileSystem(zip, java.util.Map.of("create", "true"))): zipFs =>
          val shadowed = zipFs.getPath(hostFile.toString)
          Cascades.loadFrom(shadowed).leftOrFail match
            case CvError.LoadFailed(resource, details) =>
              assertEquals(resource, shadowed.toString)
              assert(details.contains("jar"), s"expected provider scheme in details: $details")
            case other => fail(s"expected LoadFailed, got $other", other)

  test("detect on a blank image returns no rectangles and does not throw"):
    assume(cascadesShipped, "this platform ships no Haar cascades")
    val m = Cascades.load(CascadeName.FrontalFaceAlt).orFail
    m.use: c =>
      Managed.use(blank(240, 320)): img =>
        assertEquals(img.detect(c), Seq.empty[Rect])
        assertEquals(img.detect(c, minSize = None), Seq.empty[Rect])
        assertEquals(img.detect(c, scaleFactor = 1.3, minNeighbors = 5), Seq.empty[Rect])
        assertEquals(img.detect(c, minSize = Some(Size(40, 40))), Seq.empty[Rect])
      Using.resource(Image.wrap(Managed(blank(240, 320)))): image =>
        assertEquals(image.detectHaar(c, minSize = None), Seq.empty[Rect])

  test("detect rejects a scaleFactor that would never terminate"):
    assume(cascadesShipped, "this platform ships no Haar cascades")
    val m = Cascades.load(CascadeName.FrontalFaceAlt).orFail
    m.use: c =>
      Managed.use(blank(64, 64)): img =>
        rejects("scaleFactor must be greater than 1, was 1.0")(img.detect(c, scaleFactor = 1.0))
        rejects("minNeighbors cannot be negative, was -1")(img.detect(c, minNeighbors = -1))

  test("detect and detectHaar reject zero, sub-pixel, and oversized minSize values"):
    val invalidSizes = Seq(
      "0x0" -> Size(0, 0),
      "0x0" -> Size(0.5, 0.5),
      "Int.MaxValue" -> Size(Int.MaxValue.toDouble + 1, 10)
    )
    Managed.use(CascadeClassifier()): classifier =>
      Managed.use(blank(64, 64)): mat =>
        Using.resource(Image.wrap(Managed(blank(64, 64)))): image =>
          invalidSizes.foreach: (expectedFragment, minSize) =>
            rejects(expectedFragment)(mat.detect(classifier, minSize = Some(minSize)))
            rejects(expectedFragment)(image.detectHaar(classifier, minSize = Some(minSize)))

  test("detect on an empty Mat returns no rectangles rather than throwing"):
    assume(cascadesShipped, "this platform ships no Haar cascades")
    val m = Cascades.load(CascadeName.FrontalFaceAlt).orFail
    m.use: c =>
      Managed.use(Mat()): empty =>
        assertEquals(empty.detect(c), Seq.empty[Rect])

  test("a released classifier throws instead of crashing the JVM"):
    assume(cascadesShipped, "this platform ships no Haar cascades")
    val m = Cascades.load(CascadeName.Eye).orFail
    m.release()
    m.release() // idempotent: a second delete(long) would be undefined behaviour
    intercept[IllegalStateException](m.get)

  /** A grey single-channel image. Fixtures are drawn, never loaded — there is no test image in this repo. */
  private def blank(rows: Int, cols: Int): Mat =
    Mat(rows, cols, CvType.CV_8UC1, CvScalar(128))

  /** Everything else here asserts `Seq.empty` on a blank image, which an implementation of `detect` that
    * always returned nothing would also satisfy. This is the test that makes the detection path falsifiable:
    * a crude synthetic face, drawn programmatically so no image asset is needed.
    */
  private def syntheticFace(): Mat =
    val m = Mat(400, 400, CvType.CV_8UC1, CvScalar(60))
    def ellipse(cx: Int, cy: Int, rx: Int, ry: Int, v: Double): Unit =
      Imgproc.ellipse(m, CvPoint(cx, cy), CvSize(rx, ry), 0, 0, 360, CvScalar(v), -1)
    Cleanup.releasingOnFailure(m.release()):
      ellipse(200, 200, 90, 120, 200) // face
      ellipse(170, 160, 18, 10, 20) // eyes
      ellipse(230, 160, 18, 10, 20)
      ellipse(200, 205, 10, 25, 120) // nose
      ellipse(200, 260, 40, 12, 30) // mouth
      m

  test("detect finds a synthetic face, and minSize filters it out again"):
    assume(cascadesShipped, "this platform ships no Haar cascades")
    val managed = Cascades.load(CascadeName.FrontalFaceAlt).orFail
    managed.use: classifier =>
      val face = syntheticFace()
      try
        val hits = face.detect(classifier, scaleFactor = 1.05, minNeighbors = 1)
        assertEquals(hits.size, 1, s"expected exactly one detection, got $hits")
        val r = hits.head
        assert(
          r.x >= 0 && r.y >= 0 && r.x + r.width <= 400 && r.y + r.height <= 400,
          s"detection escaped the image bounds: $r"
        )

        // The same call with a minSize larger than the face must drop it. Without this the
        // 6-arg overload is never exercised and a swapped-argument bug there is invisible.
        val filtered =
          face.detect(classifier, scaleFactor = 1.05, minNeighbors = 1, minSize = Some(Size(390, 390)))
        assertEquals(filtered.size, 0, s"minSize 390x390 should have filtered everything, got $filtered")

        val kept =
          face.detect(classifier, scaleFactor = 1.05, minNeighbors = 1, minSize = Some(Size(10, 10)))
        assertEquals(kept.size, 1, s"minSize 10x10 should have kept the face, got $kept")
      finally face.release()

  test("Image.detectHaar finds the synthetic face, honours minSize, and leaves the image usable"):
    assume(cascadesShipped, "this platform ships no Haar cascades")
    val managed = Cascades.load(CascadeName.FrontalFaceAlt).orFail
    managed.use: classifier =>
      Using.resource(Image.wrap(Managed(syntheticFace()))): image =>
        val hits = image.detectHaar(classifier, scaleFactor = 1.05, minNeighbors = 1)
        assertEquals(hits.size, 1, s"expected exactly one detection, got $hits")
        val filtered =
          image.detectHaar(classifier, scaleFactor = 1.05, minNeighbors = 1, minSize = Some(Size(390, 390)))
        assertEquals(filtered, Seq.empty[Rect])
        // detectHaar borrows the image: it must still be readable afterwards.
        assertEquals((image.width, image.height), (400, 400))

  test("resolveOn propagates interrupt-shaped IOExceptions and restores the interrupt flag"):
    val resolveWith = Cascades.getClass.getDeclaredMethod(
      "resolveWith",
      classOf[String],
      classOf[CascadeName],
      classOf[Function1[?, ?]]
    )
    resolveWith.setAccessible(true)
    def invokeWith(extract: String => File | Null): Either[CvError, File] =
      try
        resolveWith
          .invoke(Cascades, "linux-x86_64", CascadeName.FrontalFaceAlt, extract)
          .asInstanceOf[Either[CvError, File]]
      catch case e: InvocationTargetException => throw e.getCause

    val closed = new ClosedByInterruptException
    val blocked = new InterruptedIOException("blocked")
    try
      val observedClosed = intercept[ClosedByInterruptException](invokeWith(_ => throw closed))
      assert(observedClosed eq closed)
      assert(Thread.currentThread().isInterrupted)
      Thread.interrupted(): Unit

      val observedBlocked = intercept[InterruptedIOException](invokeWith(_ => throw blocked))
      assert(observedBlocked eq blocked)
      assert(Thread.currentThread().isInterrupted)
      Thread.interrupted(): Unit

      val failed = invokeWith(_ => throw new IOException("disk full"))
      assert(!Thread.currentThread().isInterrupted)
      assert(failed.left.toOption.exists(_.isInstanceOf[CvError.LoadFailed]))
    finally Thread.interrupted(): Unit
