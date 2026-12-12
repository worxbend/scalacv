package scalacv

import java.nio.file.{FileSystems, Path}

import scala.util.Using

import org.opencv.core.{CvType, Mat, Scalar as CvScalar}

import scalacv.TestEither.{leftOrFail, orFail}
import scalacv.vision.*
import scalacv.vision.Dnn.given

/** The model under test is *built here*, byte by byte.
  *
  * No fixture file may be committed, and the ONNX model (YuNet) is a build-time download that would make this
  * suite need the network. So [[TinyOnnx]] emits a real ONNX ModelProto — one `Relu` over a declared input
  * shape — as protobuf wire bytes. It is 106 bytes, it costs nothing, and it makes the forward pass genuinely
  * testable: `Relu` has an exact expected output, so an implementation that forwarded the wrong blob, or
  * returned its input unchanged, fails here.
  */
class DnnTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private val Height = 4
  private val Width = 6

  /** A `Height` x `Width` BGR Mat with a distinct constant in each channel: B=10, G=20, R=30. Distinct is the
    * whole point — a uniform grey would make the channel-order assertions unfalsifiable.
    */
  private def bgrFixture(): Mat = Mat(Height, Width, CvType.CV_8UC3, CvScalar(10, 20, 30))

  /** Every float of a blob, in NCHW order. */
  private def floats(blob: Mat): Array[Float] =
    val buf = new Array[Float](blob.total.toInt)
    blob.get(Array(0, 0, 0, 0), buf)
    buf

  /** The value at `(0, channel, y, x)` of a 4-dimensional NCHW blob. */
  private def at(blob: Mat, channel: Int, y: Int, x: Int): Float =
    val w = blob.size(3)
    val h = blob.size(2)
    floats(blob)((channel * h + y) * w + x)

  private def sizes(blob: Mat): Seq[Int] = (0 until blob.dims).map(blob.size)

  // ---------------------------------------------------------------- fromOnnx

  test("fromOnnx on a path that does not exist is a Left, not a throw"):
    val missing = "/nonexistent/scalacv/definitely-not-here.onnx"
    Dnn.fromOnnx(missing).leftOrFail match
      case CvError.LoadFailed(resource, _) => assertEquals(resource, missing)
      case e => fail(s"expected a LoadFailed naming the path, got $e", e)

  test("fromOnnx on a directory is a Left"):
    TempDirs.withTempDirectory("scalacv-dnn-dir"): dir =>
      Dnn.fromOnnx(dir.toString).leftOrFail match
        case _: CvError.LoadFailed => ()
        case other => fail(s"a directory is not a model, got $other", other)

  test("fromOnnx on a file of random bytes is a Left rather than a crash"):
    val junk = new Array[Byte](4096)
    scala.util.Random(42).nextBytes(junk)
    TempDirs.withTempFile("scalacv-dnn-", "junk.onnx", junk): f =>
      // OpenCV throws from the ONNX importer; the point is that we are still alive.
      val _ = Dnn.fromOnnx(f.toString).leftOrFail
      // Asserted after the fact: the JVM survived the native failure and can still do work.
      Managed.use(bgrFixture())(m => assertEquals(m.rows, Height))

  test("fromOnnx on an empty file is a Left"):
    TempDirs.withTempFile("scalacv-dnn-", "empty.onnx", Array.emptyByteArray): f =>
      Dnn.fromOnnx(f.toString).leftOrFail match
        case _: CvError.NativeCall => ()
        case other => fail(s"a zero-byte file is not an ONNX model, got $other", other)

  test("fromOnnx loads a real ONNX graph and reports its declared output"):
    TempDirs.withTempFile("scalacv-dnn-", "relu.onnx", TinyOnnx.relu(Seq(1, 3, Height, Width))): f =>
      val net = Dnn.fromOnnx(f.toString).orFail
      net.use: n =>
        assert(!n.empty(), "a loaded net must have layers")
        // The importer renames nodes but keeps the graph's declared output blob name.
        assertEquals(n.getUnconnectedOutLayersNames.toArray.toSeq, Seq("out"))

  test("fromOnnx from a Path loads the same graph and reports a missing file as the String form does"):
    val missing = "/nonexistent/scalacv/definitely-not-here.onnx"
    assertEquals(Dnn.fromOnnx(Path.of(missing)).leftOrFail, Dnn.fromOnnx(missing).leftOrFail)
    TempDirs.withTempFile("scalacv-dnn-", "relu.onnx", TinyOnnx.relu(Seq(1, 3, Height, Width))): f =>
      val net = Dnn.fromOnnx(f).orFail
      net.use(n => assertEquals(n.getUnconnectedOutLayersNames.toArray.toSeq, Seq("out")))

  test("fromOnnx(Path) rejects a non-default filesystem Path without touching host files"):
    TempDirs.withTempFile("scalacv-dnn-zip-", ".onnx", TinyOnnx.relu(Seq(1, 3, Height, Width))): hostModel =>
      TempDirs.withTempDirectory("scalacv-dnn-zip-dir-"): dir =>
        val zip = dir.resolve("archive.zip")
        Using.resource(FileSystems.newFileSystem(zip, java.util.Map.of("create", "true"))): zipFs =>
          val shadowed = zipFs.getPath(hostModel.toString)
          Dnn.fromOnnx(shadowed).leftOrFail match
            case CvError.LoadFailed(resource, details) =>
              assertEquals(resource, shadowed.toString)
              assert(details.contains("jar"), s"expected provider scheme in details: $details")
            case other => fail(s"expected LoadFailed, got $other", other)
        Dnn.fromOnnx(hostModel).orFail.use(n => assert(!n.empty()))

  // ----------------------------------------------------------- blobFromImage

  test("blobFromImage produces a 4-dimensional NCHW blob of the requested spatial size"):
    Managed.use(bgrFixture()): src =>
      Using.resource(Dnn.blobFromImage(src, size = Some(Size(20, 10)))): blob =>
        assertEquals(blob.get.dims, 4)
        // Size is (width, height); the blob's trailing dims are (height, width). Deliberately
        // asymmetric numbers so a transposition cannot pass.
        assertEquals(sizes(blob.get), Seq(1, 3, 10, 20))
        assertEquals(blob.get.`type`, CvType.CV_32F)

  test("blobFromImage without a size keeps the source's own spatial size"):
    Managed.use(bgrFixture()): src =>
      Using.resource(Dnn.blobFromImage(src))(blob => assertEquals(sizes(blob.get), Seq(1, 3, Height, Width)))

  test("blobFromImage on a single-channel image produces a single-channel blob"):
    Managed.use(Mat(Height, Width, CvType.CV_8UC1, CvScalar(77))): src =>
      Using.resource(Dnn.blobFromImage(src)): blob =>
        assertEquals(sizes(blob.get), Seq(1, 1, Height, Width))
        assertEqualsFloat(at(blob.get, 0, 0, 0), 77f, 1e-4f)

  test("blobFromImage lays the source channels out as planes, in BGR order"):
    Managed.use(bgrFixture()): src =>
      Using.resource(Dnn.blobFromImage(src)): blob =>
        assertEqualsFloat(at(blob.get, 0, 0, 0), 10f, 1e-4f)
        assertEqualsFloat(at(blob.get, 1, 0, 0), 20f, 1e-4f)
        assertEqualsFloat(at(blob.get, 2, 0, 0), 30f, 1e-4f)

  test("swapRB actually swaps the first and third channel planes"):
    Managed.use(bgrFixture()): src =>
      Using
        .Manager: use =>
          val plain = use(Dnn.blobFromImage(src, swapRB = false))
          val swapped = use(Dnn.blobFromImage(src, swapRB = true))
          // B and R change places; G is untouched. All three assertions matter: without the middle
          // one a blob of all-30s would pass the first, and without the outer ones a no-op would.
          assertEqualsFloat(at(swapped.get, 0, 0, 0), at(plain.get, 2, 0, 0), 1e-4f)
          assertEqualsFloat(at(swapped.get, 1, 0, 0), at(plain.get, 1, 0, 0), 1e-4f)
          assertEqualsFloat(at(swapped.get, 2, 0, 0), at(plain.get, 0, 0, 0), 1e-4f)
          assertEqualsFloat(at(swapped.get, 0, 0, 0), 30f, 1e-4f)
        .get

  test("mean is subtracted before scaleFactor multiplies"):
    Managed.use(bgrFixture()): src =>
      // (10 - 4) * 2 = 12, not 10 * 2 - 4 = 16. The two orders are distinguishable on purpose.
      Using.resource(Dnn.blobFromImage(src, scaleFactor = 2.0, mean = Scalar(4, 0, 0))): blob =>
        assertEqualsFloat(at(blob.get, 0, 0, 0), 12f, 1e-4f)
        assertEqualsFloat(at(blob.get, 1, 0, 0), 40f, 1e-4f)

  test("mean is applied in the blob's channel order — after swapRB, not before"):
    Managed.use(bgrFixture()): src =>
      // Measured, not assumed: OpenCV swaps first and subtracts second, so with swapRB the first
      // mean component meets R (30), not B (10). The two readings are 30 apart here on purpose —
      // pre-swap would leave plane 0 at 30 and drive plane 2 to -20.
      Using.resource(Dnn.blobFromImage(src, mean = Scalar(30, 0, 0), swapRB = true)): blob =>
        assertEqualsFloat(at(blob.get, 0, 0, 0), 0f, 1e-4f)
        assertEqualsFloat(at(blob.get, 1, 0, 0), 20f, 1e-4f)
        assertEqualsFloat(at(blob.get, 2, 0, 0), 10f, 1e-4f)

  test("blobFromImage rejects an empty Mat and a non-positive size"):
    Managed.use(Mat()): empty =>
      intercept[IllegalArgumentException](Dnn.blobFromImage(empty).release())
    Managed.use(bgrFixture()): src =>
      intercept[IllegalArgumentException](Dnn.blobFromImage(src, size = Some(Size(0, 0))).release())

  test("blobFromImage rejects a size that truncates to zero"):
    // Size(0.5, 0.5) passes a `> 0` check but OpenCV truncates it to 0x0 — its spelling of "do not resize" —
    // and hands back an un-resized blob with nothing thrown.
    Managed.use(bgrFixture()): src =>
      val e =
        intercept[IllegalArgumentException](Dnn.blobFromImage(src, size = Some(Size(0.5, 0.5))).release())
      assert(e.getMessage.contains("0x0"), e.getMessage)
      val over = intercept[IllegalArgumentException](
        Dnn.blobFromImage(src, size = Some(Size(10, Int.MaxValue.toDouble + 1))).release()
      )
      assert(over.getMessage.contains("Int.MaxValue"), over.getMessage)

  test("blobFromImage rejects a non-finite scaleFactor or mean"):
    Managed.use(bgrFixture()): src =>
      for bad <- Seq(Double.NaN, Double.PositiveInfinity, Double.NegativeInfinity) do
        Rejects.rejects("finite scaleFactor")(Dnn.blobFromImage(src, scaleFactor = bad))
        for mean <- Seq(Scalar(bad, 0, 0), Scalar(0, bad, 0), Scalar(0, 0, bad), Scalar(0, 0, 0, bad)) do
          Rejects.rejects("finite mean")(Dnn.blobFromImage(src, mean = mean))

  // ------------------------------------------------------------------ forward

  test("forward runs the graph — a Relu clamps the negatives its input carries"):
    TempDirs.withTempFile("scalacv-dnn-", "relu.onnx", TinyOnnx.relu(Seq(1, 3, Height, Width))): f =>
      Using
        .Manager: use =>
          val net = use(Dnn.fromOnnx(f.toString).orFail)
          // mean=50 on the B channel drives that plane to 10 - 50 = -40 and leaves G at 20, R at 30.
          val src = use(Managed(bgrFixture()))
          val blob = use(Dnn.blobFromImage(src.get, mean = Scalar(50, 0, 0)))
          assertEqualsFloat(at(blob.get, 0, 0, 0), -40f, 1e-4f)

          val out = use(Dnn.forward(net.get, blob.get))
          assertEquals(sizes(out.get), Seq(1, 3, Height, Width))
          assertEqualsFloat(at(out.get, 0, 0, 0), 0f, 1e-4f) // clamped
          assertEqualsFloat(at(out.get, 1, 0, 0), 20f, 1e-4f) // untouched
          assertEqualsFloat(at(out.get, 2, 0, 0), 30f, 1e-4f) // untouched
          // The output is a distinct allocation, not an alias of the input we still own.
          assert(out.get.dataAddr != blob.get.dataAddr)
        .get

  test("each forward owns its output — a later run does not rewrite an earlier result"):
    TempDirs.withTempFile("scalacv-dnn-", "relu.onnx", TinyOnnx.relu(Seq(1, 3, Height, Width))): f =>
      Using
        .Manager: use =>
          val net = use(Dnn.fromOnnx(f.toString).orFail)
          // Two *different* inputs, which is the whole point: with one input a shared buffer is
          // indistinguishable from two copies, and every assertion below would hold either way.
          val srcA = use(Managed(bgrFixture())) // B=10
          val srcB = use(Managed(Mat(Height, Width, CvType.CV_8UC3, CvScalar(70, 80, 90))))
          val blobA = use(Dnn.blobFromImage(srcA.get))
          val blobB = use(Dnn.blobFromImage(srcB.get))

          val outA = use(Dnn.forward(net.get, blobA.get))
          assertEqualsFloat(at(outA.get, 0, 0, 0), 10f, 1e-4f)
          val outB = use(Dnn.forward(net.get, blobB.get))
          // Two headers onto the net's own reused output blob share an address; two owned copies cannot.
          assert(outA.get.dataAddr != outB.get.dataAddr, "each forward must hand back a buffer of its own")
          assertEqualsFloat(at(outA.get, 0, 0, 0), 10f, 1e-4f) // still A's answer, not overwritten by B's
          assertEqualsFloat(at(outB.get, 0, 0, 0), 70f, 1e-4f)
          // The copy must not flatten the blob back to a 2-D Mat on the way out.
          assertEquals(sizes(outA.get), Seq(1, 3, Height, Width))
        .get

  test("forward by output name gives the same result as forwarding to the end"):
    TempDirs.withTempFile("scalacv-dnn-", "relu.onnx", TinyOnnx.relu(Seq(1, 3, Height, Width))): f =>
      Using
        .Manager: use =>
          val net = use(Dnn.fromOnnx(f.toString).orFail)
          val src = use(Managed(bgrFixture()))
          val blob = use(Dnn.blobFromImage(src.get, mean = Scalar(50, 0, 0)))
          val byName = use(Dnn.forward(net.get, blob.get, Some("out")))
          val toEnd = use(Dnn.forward(net.get, blob.get))
          // Distinct buffers first: while the two results aliased the net's own output blob, the float
          // comparison below held for any implementation at all, including a broken one.
          assert(byName.get.dataAddr != toEnd.get.dataAddr, "each forward must hand back a buffer of its own")
          assertEquals(floats(byName.get).toSeq, floats(toEnd.get).toSeq)
        .get

  test("forward with an output name that does not exist is a named CvError, not a crash"):
    TempDirs.withTempFile("scalacv-dnn-", "relu.onnx", TinyOnnx.relu(Seq(1, 3, Height, Width))): f =>
      Using
        .Manager: use =>
          val net = use(Dnn.fromOnnx(f.toString).orFail)
          val src = use(Managed(bgrFixture()))
          val blob = use(Dnn.blobFromImage(src.get))
          val e =
            intercept[CvError.NativeCall](Dnn.forward(net.get, blob.get, Some("no-such-blob")).release())
          assert(e.getMessage.contains("Net.forward"), e.getMessage)
        .get

  test("forward rejects an empty net and an empty blob before reaching native code"):
    Managed.use(bgrFixture()): src =>
      Using.resource(Dnn.blobFromImage(src)): blob =>
        Using.resource(Managed(org.opencv.dnn.Net())): empty =>
          intercept[IllegalArgumentException](Dnn.forward(empty.get, blob.get).release())
    TempDirs.withTempFile("scalacv-dnn-", "relu.onnx", TinyOnnx.relu(Seq(1, 3, Height, Width))): f =>
      Using
        .Manager: use =>
          val net = use(Dnn.fromOnnx(f.toString).orFail)
          val emptyBlob = use(Managed(Mat()))
          intercept[IllegalArgumentException](Dnn.forward(net.get, emptyBlob.get).release())
        .get

  test("a released Net throws on use instead of segfaulting"):
    TempDirs.withTempFile("scalacv-dnn-", "relu.onnx", TinyOnnx.relu(Seq(1, 3, Height, Width))): f =>
      val net = Dnn.fromOnnx(f.toString).orFail
      net.release()
      net.release() // idempotent: a second delete of the same pointer is undefined behaviour
      intercept[IllegalStateException](net.get)
