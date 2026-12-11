package scalacv

import java.nio.file.{Files, Path}

import org.opencv.core.{Core, CvType, Mat, Scalar as CvScalar}

import scalacv.TestEither.{leftOrFail, orFail}
import scalacv.TestPlatform.{PngSignature, cascadesShipped}

/** The examples must produce asserted output, not merely compile.
  *
  * CannyEdges and QrDecode are required by the gate to write real, checkable output in CI; the others are
  * round-trips that would be hollow without a positive assertion, so each detects back exactly what it
  * generated.
  */
class ExamplesTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  test("CannyEdges writes a non-trivial PNG whose edges are real"):
    val png = Fixtures.shapes().use(m => CannyEdges.run(m).orFail)
    assert(png.length > 100, s"a PNG of ${png.length} bytes is implausibly small")
    // PNG magic, so we know it is actually an encoded image and not empty bytes.
    assertEquals(png.take(4).toSeq, PngSignature)
    // The edge image must contain white edge pixels — a blank result would also be a valid PNG.
    Images
      .decode(png)
      .orFail
      .use { edges =>
        // The decoded PNG is 3-channel; countNonZero needs one channel, so measure on a gray view.
        edges.cvtColor(ColorConversion.BgrToGray).use { gray =>
          val nonZero = Core.countNonZero(gray)
          assert(nonZero > 50, s"expected real edges, found only $nonZero lit pixels")
        }
      }

  test("CannyEdges.run returns the native cvtColor failure on an empty Mat instead of throwing"):
    val error = Managed.use(Mat())(m => CannyEdges.run(m).leftOrFail)
    error match
      case CvError.NativeCall(operation, _) => assertEquals(operation, "cvtColor")
      case other => fail(s"expected CvError.NativeCall, got $other", other)

  test("CannyEdges.writeTo produces a file on disk"):
    TempDirs.withTempFile("scalacv-canny-", ".png"): out =>
      val p = CannyEdges.writeTo(out)
      assert(Files.size(p) > 100, "the written PNG is implausibly small")

  test("QrDecode round-trips its payload"):
    val payload = "https://github.com/w0rxbend/scalacv"
    assertEquals(QrDecode.roundTrip(payload), Seq(payload))

  test("QrDecode finds nothing in a blank image without throwing"):
    Managed.use(Mat(200, 200, CvType.CV_8UC3, CvScalar(255, 255, 255))): blank =>
      assertEquals(QrDecode.run(blank), Seq.empty)

  test("ArucoMarkers round-trips the marker id it generated"):
    assertEquals(ArucoMarkers.roundTrip(23), Seq(23))

  test("FaceDetectHaar runs, and resolves its cascade off the platform payload"):
    // Windows ships no cascades; treat that as a skip rather than a failure.
    Fixtures.shapes().use { m =>
      FaceDetectHaar.run(m) match
        case Right(faces) => assert(faces.isEmpty, s"a blank scene produced $faces")
        case Left(err) if cascadesShipped => fail(s"unexpected cascade failure: ${err.getMessage}", err)
        case Left(err) => assume(false, s"this platform ships no Haar cascades: ${err.getMessage}")
    }

  test("Fixtures.drawn hands back the painted canvas"):
    val canvas = Fixtures.drawn(4, 6, CvType.CV_8UC1, CvScalar(0))(_.put(1, 2, 9.0): Unit)
    canvas.use { m =>
      assertEquals((m.rows, m.cols, m.`type`), (4, 6, CvType.CV_8UC1))
      assertEquals(m.get(1, 2)(0), 9.0)
      assertEquals(m.get(0, 0)(0), 0.0)
    }

  test("Fixtures.drawn releases the canvas when painting throws, and keeps the paint failure"):
    val boom = IllegalStateException("paint failed")
    var painted: Option[Mat] = None
    val thrown = intercept[IllegalStateException]:
      Fixtures.drawn(4, 6, CvType.CV_8UC3, CvScalar(1, 2, 3)) { m =>
        painted = Some(m)
        throw boom
      }
    assert(thrown eq boom, s"expected the paint failure itself, got $thrown")
    val canvas = painted.getOrElse(fail("the paint function was never called"))
    assert(canvas.empty(), "the canvas must be released when painting fails")

  test("FaceDetectHaar reports a native detect failure as a Left, not a throw"):
    // Two channels is neither grey nor BGR, so the cascade's internal grey conversion throws natively.
    Managed.use(Mat(64, 64, CvType.CV_8UC2, CvScalar(0, 0))): twoChannel =>
      FaceDetectHaar.run(twoChannel).leftOrFail match
        case err: CvError.NativeCall =>
          assertEquals(err.operation, "CascadeClassifier.detectMultiScale")
        case err if !cascadesShipped => assume(false, s"this platform ships no Haar cascades: $err")
        case other => fail(s"expected a NativeCall Left for a 2-channel image, got $other", other)

  test("FaceDetectYN.run reports an unusable model directory as a LoadFailed naming it, before any download"):
    TempDirs.withTempDirectory("scalacv-yunet-"): dir =>
      val notADirectory = Files.createFile(dir.resolve("not-a-directory"))
      Fixtures.shapes().use(m => FaceDetectYN.run(m, notADirectory)).leftOrFail match
        case CvError.LoadFailed(resource, _) => assertEquals(resource, notADirectory.toString)
        case other => fail(s"expected LoadFailed, got $other", other)

  test("ReadmeSnippets.lowLevelEdges encodes the edges of a real image as a PNG"):
    TempDirs.withTempDirectory("scalacv-readme-"): dir =>
      val input = dir.resolve("shapes.png")
      Fixtures.shapes().use(m => Images.write(input.toString, m)).orFail
      val png = ReadmeSnippets.lowLevelEdges(input.toString).orFail
      assertEquals(png.take(4).toSeq, PngSignature)

  test("every README file-writing snippet writes a single-channel edges.png with real edges"):
    // The snippets write `edges.png` into the working directory, so run them only in Mill's per-run sandbox.
    assume(sys.props("user.dir").contains("sandbox"), s"cwd ${sys.props("user.dir")} is not a Mill sandbox")
    val edges = Path.of("edges.png")
    val snippets = Seq[(String, String => Either[CvError, Unit])](
      "scopedEdges" -> ReadmeSnippets.scopedEdges,
      "threadedEdges" -> ReadmeSnippets.threadedEdges
    )
    TempDirs.withTempDirectory("scalacv-readme-"): dir =>
      val input = dir.resolve("shapes.png")
      Fixtures.shapes().use(m => Images.write(input, m)).orFail
      Cleanup.releasingAfter(Files.deleteIfExists(edges): Unit):
        snippets.foreach: (name, snippet) =>
          Files.deleteIfExists(edges): Unit
          snippet(input.toString).orFail
          Images.read(edges, ImreadFlags.Unchanged).orFail.use { m =>
            assertEquals(m.channels, 1, name)
            assert(Core.countNonZero(m) > 0, s"$name wrote a blank edges.png")
          }

  test("every README edge snippet answers a missing input with a DecodeFailed naming the path"):
    val missing = "/no/such/scalacv-readme.png"
    val snippets = Seq(
      "scopedEdges" -> (() => ReadmeSnippets.scopedEdges(missing)),
      "threadedEdges" -> (() => ReadmeSnippets.threadedEdges(missing)),
      "lowLevelEdges" -> (() => ReadmeSnippets.lowLevelEdges(missing))
    )
    snippets.foreach: (name, snippet) =>
      snippet().leftOrFail match
        case CvError.DecodeFailed(path, _) => assertEquals(path, missing, name)
        case other => fail(s"$name: expected DecodeFailed, got $other", other)

  test("Fixtures.arucoMarker pads the marker with a white quiet zone of a fifth of its size"):
    Fixtures.arucoMarker(23, 200).use { m =>
      assertEquals((m.rows, m.cols, m.`type`), (280, 280, CvType.CV_8UC3))
      assertEquals(m.get(0, 0).toSeq, Seq(255.0, 255.0, 255.0))
    }

  test("Fixtures.qrCode is a square BGR image scaled by a whole factor"):
    Fixtures.qrCode("x", 12).use { m =>
      assertEquals(m.`type`, CvType.CV_8UC3)
      assertEquals(m.rows, m.cols)
      assertEquals(m.rows % 12, 0)
    }
