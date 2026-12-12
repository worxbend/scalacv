package scalacv

import java.nio.file.{FileSystems, Files, Path}

import scala.concurrent.duration.*
import scala.util.Using

import org.opencv.core as cv
import org.opencv.core.{CvType, Mat}
import org.opencv.videoio.VideoCapture

import scalacv.Rejects.rejects
import scalacv.TestEither.{leftOrFail, orFail}

/** The high-level [[Camera]] and [[Recorder]]. Exercised entirely on the filesystem — record synthetic frames
  * with the built-in MJPG/AVI codec, then read them back — so it needs no camera and runs headless. A real
  * device is a separate, opt-in concern (see [[VideoTest]]'s SCALACV_CAMERA test).
  */
class CameraTest extends SuiteTempDirectories:

  override def beforeAll(): Unit = OpenCv.load()

  private val Width = CoreScenes.IdentifiableWidth
  private val Height = CoreScenes.IdentifiableHeight
  private val FrameCount = 8
  private val FrameSize = Size(Width.toDouble, Height.toDouble)
  private val GreyStep = 20

  /** Frame `i`: a grey that steps per frame, with a white square that tracks `i` — two ways to tell frames
    * apart, so nothing passes on a coincidence.
    */
  private def frame(i: Int): Image =
    Image.wrap(Managed(CoreScenes.identifiableFrame(i, GreyStep)))

  /** Records [[FrameCount]] synthetic frames to a fresh temp `.avi` (MJPG, the built-in codec) and returns
    * the path.
    */
  private def recordFixture(): Path =
    val dir = suiteTempDirectory("scalacv-camera")
    val file = dir.resolve("fixture.avi")
    Recorder
      .using(file.toString, FrameSize, fps = 10.0, codec = Codec.Mjpg): rec =>
        for i <- 0 until FrameCount do
          val f = frame(i)
          try rec.write(f).orFail
          finally f.close()
      .orFail
    assert(Files.size(file) > 0, "the fixture video is empty")
    file

  test("a recorder writes a video that Camera reads back, frame for frame"):
    val file = recordFixture()
    val count = Camera
      .usingFile(file.toString): cam =>
        var n = 0
        cam.foreach(): img =>
          assertEquals((img.width, img.height), (Width, Height))
          n += 1
        n
      .orFail
    assertEquals(count, FrameCount)

  test("the java.nio.file.Path overloads of Recorder and Camera open the same file as the String forms"):
    val dir = suiteTempDirectory("scalacv-camera-path")
    val file = dir.resolve("path.avi")
    Recorder
      .using(file, FrameSize, 10.0, Codec.Mjpg, true): rec =>
        Using.resource(frame(0))(rec.write(_).orFail)
      .orFail
    Recorder.open(dir.resolve("default.avi"), FrameSize).orFail.close()
    Camera.openFile(file).orFail.close()
    val count = Camera
      .usingFile(file, CaptureOptions.Default): cam =>
        var n = 0
        cam.foreach(_ => n += 1)
        n
      .orFail
    assertEquals(count, 1)

    val openFullOut = dir.resolve("open-full.avi")
    val recFull = Recorder.open(openFullOut, FrameSize, 10.0, Codec.Mjpg, true).orFail
    try Using.resource(frame(0))(recFull.write(_).orFail)
    finally recFull.close()
    val camWithOpts = Camera.openFile(openFullOut, CaptureOptions(warmupFrames = Some(0))).orFail
    try
      var n = 0
      camWithOpts.foreach(attemptsPerFrame = 1)(_ => n += 1)
      assertEquals(n, 1)
    finally camWithOpts.close()

    val usingDefaultOut = dir.resolve("using-default.avi")
    Recorder
      .using(usingDefaultOut, FrameSize)(rec => Using.resource(frame(0))(rec.write(_).orFail))
      .orFail
    val defaultCount = Camera
      .usingFile(usingDefaultOut): cam =>
        var n = 0
        cam.foreach(attemptsPerFrame = 1)(_ => n += 1)
        n
      .orFail
    assertEquals(defaultCount, 1)

    val fixture = recordFixture()
    val recToDefault = dir.resolve("record-to-default.avi")
    val recToFull = dir.resolve("record-to-full.avi")
    val writtenDefault = Camera
      .usingFile(fixture)(_.recordTo(recToDefault)(_.gray.convert(ColorConversion.GrayToBgr)))
      .flatMap(identity)
    assertEquals(writtenDefault, Right(FrameCount.toLong))
    assert(Files.size(recToDefault) > 0, "recordTo(Path) output is empty")

    val writtenFull = Camera
      .usingFile(fixture)(_.recordTo(recToFull, 25.0, Codec.Mjpg, 1)(_.gray))
      .flatMap(identity)
    assertEquals(writtenFull, Right(FrameCount.toLong))
    Camera.usingFile(recToFull)(cam => assertEqualsDouble(cam.fps, 25.0, 0.5)).orFail

  test(
    "the Path overloads of Recorder and Camera reject non-default filesystems without touching host files"
  ):
    val hostVideo = recordFixture()
    val dir = suiteTempDirectory("scalacv-camera-zip")
    val zip = dir.resolve("archive.zip")
    val hostOut = dir.resolve("should-not-exist.avi")
    def assertLoadFailed(err: CvError, expectedPath: Path)(using munit.Location): Unit =
      err match
        case CvError.LoadFailed(resource, details) =>
          assertEquals(resource, expectedPath.toString)
          assert(details.contains("jar"), s"expected provider scheme in details: $details")
        case other => fail(s"expected LoadFailed, got $other", other)
    def assertEncodeFailed(err: CvError, expectedPath: Path)(using munit.Location): Unit =
      err match
        case CvError.EncodeFailed(path, details) =>
          assertEquals(path, expectedPath.toString)
          assert(details.contains("jar"), s"expected provider scheme in details: $details")
        case other => fail(s"expected EncodeFailed, got $other", other)

    Using.resource(FileSystems.newFileSystem(zip, java.util.Map.of("create", "true"))): zipFs =>
      val shadowedIn = zipFs.getPath(hostVideo.toString)
      val shadowedOut = zipFs.getPath(hostOut.toString)

      assertLoadFailed(Recorder.open(shadowedOut, FrameSize).leftOrFail, shadowedOut)
      assertLoadFailed(Recorder.open(shadowedOut, FrameSize, 10.0, Codec.Mjpg, true).leftOrFail, shadowedOut)

      var ranUsing = false
      assertLoadFailed(Recorder.using(shadowedOut, FrameSize)(_ => ranUsing = true).leftOrFail, shadowedOut)
      assertLoadFailed(
        Recorder.using(shadowedOut, FrameSize, 10.0, Codec.Mjpg, true)(_ => ranUsing = true).leftOrFail,
        shadowedOut
      )
      assert(!ranUsing, "Recorder.using must not invoke body on non-default Path")
      assert(!Files.exists(hostOut), "non-default Path must not create host file")

      assertLoadFailed(Camera.openFile(shadowedIn).leftOrFail, shadowedIn)
      assertLoadFailed(Camera.openFile(shadowedIn, CaptureOptions.Default).leftOrFail, shadowedIn)

      var ranCamera = false
      assertLoadFailed(Camera.usingFile(shadowedIn)(_ => ranCamera = true).leftOrFail, shadowedIn)
      assertLoadFailed(
        Camera.usingFile(shadowedIn, CaptureOptions.Default)(_ => ranCamera = true).leftOrFail,
        shadowedIn
      )
      assert(!ranCamera, "Camera.usingFile must not invoke body on non-default Path")

      // Existing parameter require checks still fire before filesystem validation.
      rejects("at least one whole pixel per side")(Recorder.open(shadowedOut, Size(0, 10)))
      rejects("fps must be positive and finite")(
        Recorder.open(shadowedOut, FrameSize, 0.0, Codec.Mjpg, true)
      )
      rejects("at least one whole pixel per side")(Recorder.using(shadowedOut, Size(0, 10))(_ => ()))
      rejects("fps must be positive and finite")(
        Recorder.using(shadowedOut, FrameSize, -1.0, Codec.Mjpg, true)(_ => ())
      )

      val closedCam = Camera.openFile(hostVideo).orFail
      try
        var transformed = false
        assertEncodeFailed(
          closedCam.recordTo(shadowedOut) { img => transformed = true; img }.leftOrFail,
          shadowedOut
        )
        assertEncodeFailed(
          closedCam.recordTo(shadowedOut, 10.0, Codec.Mjpg, 1) { img => transformed = true; img }.leftOrFail,
          shadowedOut
        )
        assert(!transformed, "recordTo must not invoke transform on non-default Path")
        assert(!Files.exists(hostOut), "recordTo with non-default Path must not create host file")
        rejects("attemptsPerFrame must be at least 1")(
          closedCam.recordTo(shadowedOut, 0.0, Codec.Mjpg, 0)(identity)
        )
      finally closedCam.close()

      intercept[IllegalStateException](closedCam.recordTo(shadowedOut)(identity))
      intercept[IllegalStateException](closedCam.recordTo(shadowedOut, 0.0, Codec.Mjpg, 1)(identity))

  test("foreach accepts a bare frame callback and the for-comprehension form"):
    val file = recordFixture()
    var n = 0
    Camera
      .usingFile(file.toString)(cam => cam.foreach(_ => n += 1))
      .orFail
    assertEquals(n, FrameCount)
    var m = 0
    Camera
      .usingFile(file.toString)(cam => for frame <- cam do m += 1)
      .orFail
    assertEquals(m, FrameCount)

  test("frame.copy is closed when Camera.foreach returns, while frame.copy.detach stays alive across frames"):
    val file = recordFixture()
    val scopedCopies = scala.collection.mutable.ArrayBuffer.empty[Image]
    val detachedCopies = scala.collection.mutable.ArrayBuffer.empty[Image]
    Cleanup.releasingEachAfter(detachedCopies)(_.close()):
      Camera
        .usingFile(file.toString): cam =>
          cam.foreach(attemptsPerFrame = 1): frame =>
            if detachedCopies.size < 2 then
              scopedCopies += frame.copy
              detachedCopies += frame.copy.detach
        .orFail
      assertEquals(scopedCopies.size, 2)
      assertEquals(detachedCopies.size, 2)
      scopedCopies.foreach(copy => intercept[IllegalStateException](copy.width))
      for (img, i) <- detachedCopies.zipWithIndex do
        val grey = img.mat.get(40, 8)(0)
        val expected = CoreScenes.identifiableGrey(i, GreyStep)
        assert(math.abs(grey - expected) < 8, s"detached frame $i reads $grey, expected about $expected")

  test("snapshot grabs a single owned frame"):
    val file = recordFixture()
    Camera
      .usingFile(file.toString): cam =>
        val img = cam.snapshot().orFail
        try assertEquals((img.width, img.height), (Width, Height))
        finally img.close()
      .orFail

  test("take returns the requested number of owned frames"):
    val file = recordFixture()
    Camera
      .usingFile(file.toString): cam =>
        val frames = cam.take(3)
        Cleanup.releasingEachAfter(frames)(_.close()):
          assertEquals(frames.size, 3)
          frames.foreach(img => assertEquals(img.width, Width))
      .orFail

  test("recordTo pipes every frame through a transform into a new video"):
    val file = recordFixture()
    val out = suiteTempDirectory("scalacv-camera-out").resolve("out.avi")
    val written: Either[CvError, Long] =
      Camera
        .usingFile(file.toString): cam =>
          cam.recordTo(out.toString, codec = Codec.Mjpg)(_.gray.convert(ColorConversion.GrayToBgr))
        .flatMap(identity)
    assertEquals(written, Right(FrameCount.toLong))
    assert(Files.size(out) > 0, "the piped video is empty")

  test("info reports the geometry the video was written with"):
    val file = recordFixture()
    Camera
      .usingFile(file.toString): cam =>
        assertEquals((cam.info.width, cam.info.height), (Width, Height))
      .orFail

  test("opening a nonexistent video is a Left naming the path, not a throw"):
    val missing = "/no/such/scalacv-video.avi"
    val error = Camera.openFile(missing).leftOrFail
    assert(error.getMessage.contains(missing), s"the Left should name the path: ${error.getMessage}")

  test("a recorder on an unwritable path is a Left naming the path and the codec, not a throw"):
    val unwritable = "/no/such/dir/scalacv-out.avi"
    val error = Recorder.open(unwritable, FrameSize, codec = Codec.Mjpg).leftOrFail
    assert(error.getMessage.contains(unwritable), s"the Left should name the path: ${error.getMessage}")
    error match
      case CvError.LoadFailed(_, details) =>
        assert(details.contains(Codec.Mjpg.toString), s"the details should name the codec: $details")
      case other => fail(s"expected LoadFailed, got $other", other)

  test("the default codec opens a writer on this build"):
    val dir = suiteTempDirectory("scalacv-camera-default")
    val out = dir.resolve("default.avi")
    // Deliberately no `codec` argument. Every other case here passes Codec.Mjpg explicitly, which is exactly
    // how a default that no OpenCV build can open stayed unnoticed: nothing exercised it.
    Recorder.open(out.toString, FrameSize).orFail.close()

  test("writing a frame that is not 8-bit is a rejected precondition"):
    val out = suiteTempDirectory("scalacv-camera-depth").resolve("out.avi")
    val rec = Recorder.open(out.toString, FrameSize, codec = Codec.Mjpg).orFail
    try
      // What a Sobel asked for Float32 output, or a raw disparity map, hands you. The MJPG encoder
      // takes it, reinterprets the float bytes as pixels and reports success, so the precondition is
      // the only thing between the caller and a playable file of noise.
      val float = Mat(Height, Width, CvType.CV_32FC3, cv.Scalar(0.25, 0.5, 0.75))
      try intercept[IllegalArgumentException](rec.write(float))
      finally float.release()
    finally rec.close()

  test("a colour recorder returns a Left for a 1-channel frame"):
    val out = suiteTempDirectory("scalacv-camera-colour").resolve("out.avi")
    val rec = Recorder.open(out.toString, FrameSize, codec = Codec.Mjpg).orFail
    try
      val grey = Mat(Height, Width, CvType.CV_8UC1, cv.Scalar(128))
      try
        rec.write(grey).leftOrFail match
          case CvError.EncodeFailed(path, _) => assertEquals(path, out.toString)
          case other => fail(s"expected EncodeFailed, got $other", other)
      finally grey.release()
    finally rec.close()

  test("a greyscale recorder returns a Left for a 3-channel frame"):
    val out = suiteTempDirectory("scalacv-camera-grey").resolve("out.avi")
    val rec = Recorder.open(out.toString, FrameSize, codec = Codec.Mjpg, color = false).orFail
    try
      val bgr = Mat(Height, Width, CvType.CV_8UC3, cv.Scalar(10, 20, 30))
      try
        rec.write(bgr).leftOrFail match
          case CvError.EncodeFailed(path, _) => assertEquals(path, out.toString)
          case other => fail(s"expected EncodeFailed, got $other", other)
      finally bgr.release()
    finally rec.close()

  test("recordTo opens a greyscale stream for a 1-channel transform"):
    val file = recordFixture()
    val out = suiteTempDirectory("scalacv-camera-gray").resolve("out.avi")
    val written = Camera
      .usingFile(file.toString)(cam => cam.recordTo(out.toString, codec = Codec.Mjpg)(_.gray))
      .flatMap(identity)
    assert(written.exists(_ > 0), s"a greyscale transform recorded nothing: $written")
    assert(Files.size(out) > 0, "the greyscale video is empty")

  test("recordTo sizes the writer from the transformed frame, so a resizing transform records"):
    val file = recordFixture()
    val out = suiteTempDirectory("scalacv-camera-resize").resolve("out.avi")
    val written: Either[CvError, Long] =
      Camera
        .usingFile(file.toString): cam =>
          cam.recordTo(out.toString, codec = Codec.Mjpg)(_.resize(Width / 2, Height / 2))
        .flatMap(identity)
    assertEquals(written, Right(FrameCount.toLong))
    Camera
      .usingFile(out.toString): cam =>
        assertEquals((cam.info.width, cam.info.height), (Width / 2, Height / 2))
      .orFail

  test("recordTo reports a mid-stream size change as a Left, not a thrown precondition"):
    val file = recordFixture()
    val out = suiteTempDirectory("scalacv-camera-midstream").resolve("out.avi")
    var seen = 0
    val written: Either[CvError, Long] =
      Camera
        .usingFile(file.toString): cam =>
          cam.recordTo(out.toString, codec = Codec.Mjpg): img =>
            seen += 1
            // Stands in for a source that renegotiates its resolution part-way through, which no file
            // fixture can produce: the second frame no longer matches the geometry the writer opened with.
            if seen == 1 then img.resize(Width, Height) else img.resize(Width / 2, Height / 2)
        .flatMap(identity)
    written.leftOrFail match
      case _: CvError.EncodeFailed => ()
      case other => fail(s"expected an EncodeFailed Left, got $other", other)

  test("recordTo returns a raw native failure from the transform as its own NativeCall Left"):
    val file = recordFixture()
    val out = suiteTempDirectory("scalacv-camera-native").resolve("out.avi")
    // Inspected inside usingFile, whose own Cv.attempt would otherwise mask an escape from recordTo.
    val outcome: Either[CvError, Either[CvError, Long]] =
      Camera.usingFile(file.toString): cam =>
        cam.recordTo(out.toString, codec = Codec.Mjpg)(_ => throw cv.CvException("simulated native failure"))
    outcome.orFail.leftOrFail match
      case _: CvError.NativeCall => ()
      case other => fail(s"expected recordTo itself to return a NativeCall Left, got $other", other)

  test("recordTo rejects a transform that widens the depth and still closes the processed frame"):
    val file = recordFixture()
    val out = suiteTempDirectory("scalacv-camera-float").resolve("out.avi")
    var processed: Option[Image] = None
    val e = Using.resource(Camera.openFile(file.toString).orFail): cam =>
      intercept[IllegalArgumentException]:
        cam.recordTo(out.toString, codec = Codec.Mjpg, attemptsPerFrame = 1): frame =>
          val widened = Image.wrap(Managed(Mat(frame.height, frame.width, CvType.CV_32FC3, cv.Scalar.all(0))))
          frame.close()
          processed = Some(widened)
          widened
    assert(e.getMessage.contains("8-bit"), e.getMessage)
    assert(processed.isDefined, "the transform must have run")
    intercept[IllegalStateException](processed.orFail("the transformed frame").width): Unit
    assert(!Files.exists(out), "a rejected CV_32FC3 first frame must not create an output file")

  test("recordTo with a CV_32FC3 or CV_8UC2 first frame does not create the output file"):
    val file = recordFixture()
    val dir = suiteTempDirectory("scalacv-camera-invalid-first")
    val floatOut = dir.resolve("float.avi")
    val floatErr = Using.resource(Camera.openFile(file.toString).orFail): cam =>
      intercept[IllegalArgumentException]:
        cam.recordTo(floatOut.toString, fps = 10.0, codec = Codec.Mjpg, attemptsPerFrame = 1): frame =>
          Image.wrap(Managed(Mat(frame.height, frame.width, CvType.CV_32FC3, cv.Scalar.all(0))))
    assert(floatErr.getMessage.contains("8-bit"), floatErr.getMessage)
    assert(!Files.exists(floatOut), "a CV_32FC3 first frame must not create an output file on disk")

    val twoChOut = dir.resolve("two-ch.avi")
    val twoChOutcome =
      Camera
        .usingFile(file.toString): cam =>
          cam.recordTo(twoChOut.toString, fps = 10.0, codec = Codec.Mjpg, attemptsPerFrame = 1): frame =>
            Image.wrap(Managed(Mat(frame.height, frame.width, CvType.CV_8UC2, cv.Scalar(10, 20))))
        .flatMap(identity)
    twoChOutcome.leftOrFail match
      case CvError.EncodeFailed(path, details) =>
        assertEquals(path, twoChOut.toString)
        assert(details.contains("2-channel"), details)
      case other => fail(s"expected EncodeFailed, got $other", other)
    assert(!Files.exists(twoChOut), "a CV_8UC2 first frame must not create an output file on disk")

  test("recordTo on a closed camera throws IllegalStateException even when explicit fps > 0 is given"):
    val file = recordFixture()
    val out = suiteTempDirectory("scalacv-camera-closed-fps").resolve("out.avi")
    val cam = Camera.openFile(file.toString).orFail
    cam.close()
    intercept[IllegalStateException](cam.recordTo(out.toString, fps = 25.0)(identity))
    assert(!Files.exists(out), "a closed camera must not create an output file")

  test("recordTo on an exhausted source writes nothing and creates no file"):
    val file = recordFixture()
    val dir = suiteTempDirectory("scalacv-camera-empty")
    val out = dir.resolve("empty.avi")
    val written: Either[CvError, Long] =
      Camera
        .usingFile(file.toString): cam =>
          cam.foreach()(_ => ())
          cam.recordTo(out.toString, codec = Codec.Mjpg, attemptsPerFrame = 1)(
            _.gray.convert(ColorConversion.GrayToBgr)
          )
        .flatMap(identity)
    assertEquals(written, Right(0L))
    assert(!Files.exists(out), "with no frames there is nothing to size a writer from, so no file")

  test("writing a frame of the wrong size is a rejected precondition"):
    val out = suiteTempDirectory("scalacv-camera-mismatch").resolve("out.avi")
    val rec = Recorder.open(out.toString, FrameSize, codec = Codec.Mjpg).orFail
    try
      val wrong = Image.blank(Width * 2, Height)
      try intercept[IllegalArgumentException](rec.write(wrong))
      finally wrong.close()
    finally rec.close()

  test("foreach closes every frame it hands out, even when the body throws"):
    val file = recordFixture()
    var seen = Vector.empty[Image]
    Camera
      .usingFile(file.toString): cam =>
        cam.foreach(attemptsPerFrame = 1): img =>
          seen :+= img
          assert(!img.mat.empty(), "a frame must be live inside the body")
      .orFail
    assertEquals(seen.size, FrameCount)
    seen.foreach(img => intercept[IllegalStateException](img.mat))

    var leaked: Option[Image] = None
    // `usingFile` folds a CvError thrown by the body into a Left (as Image.reading does), but any other
    // exception still escapes as a throw — the finally blocks in foreach and scoped are what is under test
    // here. The message check keeps an IllegalStateException from a double release inside the scope from
    // passing as the expected exception.
    val stopped = intercept[RuntimeException]:
      Camera.usingFile(file.toString): cam =>
        cam.foreach(attemptsPerFrame = 1): img =>
          leaked = Some(img)
          throw RuntimeException("stop")
    assertEquals(stopped.getMessage, "stop")
    intercept[IllegalStateException](leaked.orFail("the frame handed to the throwing body").width)

  test("usingFile folds a CvError thrown by the body into a Left, and still closes the camera"):
    val file = recordFixture()
    var escaped: Option[Camera] = None
    val thrown = CvError.NativeCall("boom", org.opencv.core.CvException("boom"))
    val result = Camera.usingFile(file.toString): cam =>
      escaped = Some(cam)
      throw thrown
    assert(result.leftOrFail eq thrown, s"expected the thrown error itself, got $result")
    intercept[IllegalStateException](escaped.orFail("the camera handed to the body").capture)

  test("usingFile closes the camera on the way out of a failing body"):
    val file = recordFixture()
    var escaped: Option[Camera] = None
    val stopped = intercept[RuntimeException]:
      Camera.usingFile(file.toString): cam =>
        escaped = Some(cam)
        throw RuntimeException("stop")
    assertEquals(stopped.getMessage, "stop")
    intercept[IllegalStateException](escaped.orFail("the camera handed to the body").capture)

  test("usingFile never runs the body for a source that did not open"):
    var ran = false
    val missing = Camera.usingFile("/no/such/scalacv.avi"): _ =>
      ran = true
      0
    // OpenCV's open itself throws for a file it cannot open, so the Left is the NativeCall wrapping it.
    val notOpened = missing.leftOrFail
    assert(
      notOpened.isInstanceOf[CvError.NativeCall],
      s"a missing source must be a NativeCall from the open, got $notOpened"
    )
    assert(!ran, "the body must not run for a source that did not open")

  test(
    "Recorder.using closes on normal return and exception, folds CvError into Left, and skips body on unwritable path"
  ):
    val dir = suiteTempDirectory("scalacv-rec-using-own")
    val normalOut = dir.resolve("normal.avi")
    var normalRec: Option[Recorder] = None
    Recorder
      .using(normalOut.toString, FrameSize, 10.0, Codec.Mjpg): rec =>
        normalRec = Some(rec)
        Using.resource(frame(0))(rec.write(_).orFail)
      .orFail
    intercept[IllegalStateException](normalRec.orFail("recorder").writer)
    val readCount = Camera
      .usingFile(normalOut): cam =>
        var n = 0
        cam.foreach(attemptsPerFrame = 1)(_ => n += 1)
        n
      .orFail
    assertEquals(readCount, 1)

    val failingOut = dir.resolve("failing.avi")
    var failingRec: Option[Recorder] = None
    val failure = RuntimeException("recorder stop")
    val thrown = intercept[RuntimeException]:
      Recorder.using(failingOut.toString, FrameSize, 10.0, Codec.Mjpg): rec =>
        failingRec = Some(rec)
        throw failure
    assert(thrown eq failure)
    intercept[IllegalStateException](failingRec.orFail("recorder").writer)

    val cvErrorOut = dir.resolve("cverror.avi")
    var cvErrorRec: Option[Recorder] = None
    val cvFailure = CvError.NativeCall("recorder boom", cv.CvException("recorder boom"))
    val cvResult = Recorder.using(cvErrorOut.toString, FrameSize, 10.0, Codec.Mjpg): rec =>
      cvErrorRec = Some(rec)
      throw cvFailure
    assert(cvResult.leftOrFail eq cvFailure, s"expected the thrown error itself, got $cvResult")
    intercept[IllegalStateException](cvErrorRec.orFail("recorder").writer)

    var ran = false
    val unwritable = "/no/such/dir/scalacv-rec-unwritable.avi"
    val openErr = Recorder
      .using(unwritable, FrameSize, codec = Codec.Mjpg): _ =>
        ran = true
        0
      .leftOrFail
    assert(!ran, "Recorder.using must not run body when open fails")
    assert(openErr.getMessage.contains(unwritable), openErr.getMessage)

  test(
    "Camera.open and Camera.using reject negative indices and return Left without running body for missing index 9999"
  ):
    rejects("a camera index cannot be negative")(Camera.open(-1, CaptureOptions.Default))
    var negativeRan = false
    rejects("a camera index cannot be negative"):
      Camera.using(-1, CaptureOptions.Default): _ =>
        negativeRan = true
        0
    assert(!negativeRan, "Camera.using must not run body on negative index")

    val openErr = Camera.open(9999, CaptureOptions.Default).leftOrFail
    assert(openErr.getMessage.contains("camera 9999"), openErr.getMessage)

    var missingRan = false
    val usingErr = Camera
      .using(9999, CaptureOptions.Default): _ =>
        missingRan = true
        0
      .leftOrFail
    assert(!missingRan, "Camera.using must not run body when device index cannot open")
    assert(usingErr.getMessage.contains("camera 9999"), usingErr.getMessage)

  test("take rejects a negative count and take(0) is Nil"):
    val file = recordFixture()
    Camera
      .usingFile(file.toString): cam =>
        intercept[IllegalArgumentException](cam.take(-1))
        assertEquals(cam.take(0), Nil)
      .orFail

  test("taken frames are distinct owned copies, not views of one buffer"):
    val file = recordFixture()
    Camera
      .usingFile(file.toString): cam =>
        val two = cam.take(2, attemptsPerFrame = 1)
        Cleanup.releasingEachAfter(two)(_.close()):
          assertEquals(two.map(_.mat.getNativeObjAddr).distinct.size, 2, "the taken frames alias each other")
          // Two references to one decode buffer would both read the second frame's grey; owned copies keep
          // their own. Sampled below the marker row, within the tolerance VideoTest uses for MJPG.
          for (img, i) <- two.zipWithIndex do
            val grey = img.mat.get(40, 8)(0)
            val expected = CoreScenes.identifiableGrey(i, GreyStep)
            assert(math.abs(grey - expected) < 8, s"frame $i reads $grey, expected about $expected")
      .orFail

  test("take past the end is shorter, never padded"):
    val file = recordFixture()
    Camera
      .usingFile(file.toString): cam =>
        cam.taking(2, attemptsPerFrame = 1)(imgs => assertEquals(imgs.size, 2))
        val rest = cam.take(FrameCount + 5, attemptsPerFrame = 1)
        Cleanup.releasingEachAfter(rest)(_.close()):
          assertEquals(rest.size, FrameCount - 2)
      .orFail

  test("snapshot on an exhausted source is an EndOfStream Left naming the source"):
    val file = recordFixture()
    Camera
      .usingFile(file.toString): cam =>
        cam.foreach(attemptsPerFrame = 1)(_ => ())
        cam.snapshot(attemptsPerFrame = 1).leftOrFail match
          case e: CvError.EndOfStream =>
            assert(
              e.getMessage.contains(file.toString),
              s"the error should name the exhausted file, not the bare word 'camera': ${e.getMessage}"
            )
          case other => fail(s"expected an EndOfStream, got $other", other)
      .orFail

  test("a recorder rejects a non-positive fps or frame size as a programmer error, not a Left"):
    val out = suiteTempDirectory("scalacv-rec-params").resolve("out.avi")
    rejects("fps must be positive and finite")(Recorder.open(out.toString, FrameSize, fps = 0))
    rejects("fps must be positive and finite")(Recorder.open(out.toString, FrameSize, fps = -1))
    rejects("at least one whole pixel per side")(Recorder.open(out.toString, Size(0, 10)))
    rejects("fps must be positive and finite")(
      Recorder.open(out.toString, FrameSize, fps = Double.PositiveInfinity)
    )
    // Positive, but truncates to 0x0 natively: the writer opens, then every write fails to match 0x0.
    rejects("at least one whole pixel per side")(Recorder.open(out.toString, Size(0.5, 0.5)))
    rejects("Int.MaxValue")(Recorder.open(out.toString, Size(Int.MaxValue.toDouble + 1, 10)))

  test("a recorder borrows the frame it writes"):
    val out = suiteTempDirectory("scalacv-rec-borrow").resolve("out.avi")
    Recorder
      .using(out.toString, FrameSize, codec = Codec.Mjpg): rec =>
        val img = frame(0)
        try
          rec.write(img).orFail
          assertEquals((img.width, img.height), (Width, Height), "write must borrow, not consume")
        finally img.close()
      .orFail

  test("a recorder is dead but harmless after close, and close is idempotent"):
    val out = suiteTempDirectory("scalacv-rec-lifecycle").resolve("out.avi")
    val rec = Recorder.open(out.toString, FrameSize, codec = Codec.Mjpg).orFail
    try
      val img = frame(0)
      try rec.write(img).orFail
      finally img.close()
    finally rec.close()
    rec.close()
    // The size and depth preconditions still pass on a closed recorder; it is the spent handle that
    // refuses, and it does so on the Scala side rather than as a native write into a released writer.
    val again = frame(1)
    try intercept[IllegalStateException](rec.write(again))
    finally again.close()
    intercept[IllegalStateException](rec.writer)
    val readBack = Camera
      .usingFile(out.toString): cam =>
        var n = 0
        cam.foreach(attemptsPerFrame = 1)(_ => n += 1)
        n
      .orFail
    assertEquals(readBack, 1, "close must finalise the file with the one frame that was written")

  test("a closed recorder rejects wrong-size, non-8-bit and 1-channel frames with IllegalStateException"):
    val out = suiteTempDirectory("scalacv-rec-closed-invalid").resolve("out.avi")
    val rec = Recorder.open(out.toString, FrameSize, codec = Codec.Mjpg).orFail
    rec.close()
    Managed.use(Mat(Height, Width * 2, CvType.CV_8UC3, cv.Scalar(0, 0, 0))): wrongSize =>
      intercept[IllegalStateException](rec.write(wrongSize))
    Managed.use(Mat(Height, Width, CvType.CV_32FC3, cv.Scalar(0.25, 0.5, 0.75))): non8Bit =>
      intercept[IllegalStateException](rec.write(non8Bit))
    Managed.use(Mat(Height, Width, CvType.CV_8UC1, cv.Scalar(128))): oneChannel =>
      intercept[IllegalStateException](rec.write(oneChannel))
    Using.resource(Image.blank(Width * 2, Height)): wrongSizeImage =>
      intercept[IllegalStateException](rec.write(wrongSizeImage))

  test("recordTo writes at the source's fps by default and at the explicit fps when one is given"):
    val file = recordFixture()
    val dir = suiteTempDirectory("scalacv-camera-fps")
    val byDefault = dir.resolve("byDefault.avi")
    val explicit = dir.resolve("explicit.avi")
    Camera
      .usingFile(file.toString)(cam => cam.recordTo(byDefault.toString, attemptsPerFrame = 1)(identity))
      .flatMap(identity)
      .orFail
    Camera
      .usingFile(byDefault.toString)(cam => assertEqualsDouble(cam.fps, 10.0, 0.5))
      .orFail

    Camera
      .usingFile(file.toString): cam =>
        cam.recordTo(explicit.toString, fps = 25.0, attemptsPerFrame = 1)(identity)
      .flatMap(identity)
      .orFail
    Camera
      .usingFile(explicit.toString)(cam => assertEqualsDouble(cam.fps, 25.0, 0.5))
      .orFail

  test("recordTo derives the rate from the source for a NaN or -Infinity fps"):
    val file = recordFixture()
    val dir = suiteTempDirectory("scalacv-camera-fps-unusable")
    for (label, fps) <- Seq("nan" -> Double.NaN, "negInf" -> Double.NegativeInfinity) do
      val out = dir.resolve(s"$label.avi")
      val written = Camera
        .usingFile(file.toString)(cam =>
          cam.recordTo(out.toString, fps = fps, attemptsPerFrame = 1)(identity)
        )
        .flatMap(identity)
      assertEquals(written, Right(FrameCount.toLong), s"fps = $fps must record every frame")
      Camera
        .usingFile(out.toString)(cam => assertEqualsDouble(cam.fps, 10.0, 0.5, s"fps = $fps"))
        .orFail

  test("Video.frames hands the capture back with the exception mode it found, even when the block throws"):
    val file = recordFixture()
    Camera
      .usingFile(file.toString): cam =>
        val capture = cam.capture
        capture.setExceptionMode(true)
        val inside = Video.frames(capture): it =>
          val mode = capture.getExceptionMode
          it.next()
          mode
        assert(!inside, "the loop needs exception mode off to tell end-of-file from a broken stream")
        assert(capture.getExceptionMode, "the caller's exception mode must be restored")

        var escaped: Option[Iterator[BorrowedMat]] = None
        val boom = RuntimeException("boom")
        val thrown = intercept[RuntimeException]:
          Video.frames(capture): it =>
            escaped = Some(it)
            it.next()
            throw boom
        assert(thrown eq boom, s"frames must rethrow the block's own exception, got $thrown")
        assert(capture.getExceptionMode, "restored on the throw path too")
        assert(
          !escaped.orFail("the frames iterator").hasNext,
          "an iterator whose block threw must be retired"
        )

        assertEquals(Video.frames(capture)(_.size), FrameCount - 2, "exactly one frame per block was pulled")
      .orFail

  test("Video.info refuses a capture that is not open"):
    val capture = VideoCapture()
    try intercept[IllegalArgumentException](Video.info(capture))
    finally capture.release()

  test("CaptureOptions accepts timeouts that fit OpenCV's int milliseconds and rejects the rest"):
    for ms <- Seq(1L, 1000L, Int.MaxValue.toLong) do
      CaptureOptions(openTimeout = Some(ms.millis))
      CaptureOptions(readTimeout = Some(ms.millis))
    for d <- Seq(0.millis, -1.millis, (Int.MaxValue.toLong + 1).millis, 30.days) do
      intercept[IllegalArgumentException](CaptureOptions(openTimeout = Some(d)))
      intercept[IllegalArgumentException](CaptureOptions(readTimeout = Some(d)))
    assertEquals(
      CaptureOptions.withTimeout(3.seconds, CaptureBackend.FFmpeg),
      CaptureOptions(CaptureBackend.FFmpeg, Some(3.seconds), Some(3.seconds))
    )
