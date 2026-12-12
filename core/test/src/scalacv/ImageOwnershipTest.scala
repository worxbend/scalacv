package scalacv

import java.nio.file.Files

import scala.util.Using

import org.opencv.core.Mat

import scalacv.Rejects.rejects
import scalacv.TestEither.{leftOrFail, orFail}

/** The ownership promises [[Image]] makes on its *failure* paths.
  *
  * The happy-path discipline — a transform spends, a query borrows, a terminal releases — is pinned in
  * `ImageTest`. What is pinned here is the half that only shows when something goes wrong: a transform that
  * fails inside OpenCV must still free its source, a terminal that answers `Left` must still release, a
  * precondition that fires before the Mat is touched must *not* spend the image, and a borrowed argument must
  * come back alive. Kept as its own suite on purpose (see `docs/mdoc/testing.md`): a regression in any of
  * these is the kind that segfaults, and a crash here names the offender instead of taking a shared JVM down.
  *
  * `dataAddr() == 0L` is the leak predicate: it is the native buffer pointer itself, which `Mat.release`
  * drops, so it says whether the memory was freed rather than whether RSS happened to shrink.
  */
class ImageOwnershipTest extends SuiteTempDirectories:

  override def beforeAll(): Unit = OpenCv.load()

  test(
    "a transform that fails natively surfaces CvError.NativeCall naming the op, spends the image and frees the source Mat"
  ):
    // Three channels: equalizeHist accepts CV_8UC1 only, so the failure comes from inside OpenCV, past every
    // check this library runs itself — the path `transform`'s finally exists for.
    val img = Image.blank(16, 16)
    val raw = img.mat
    val e = intercept[CvError.NativeCall](img.equalizeHist)
    assertEquals(e.operation, "equalizeHist")
    intercept[IllegalStateException](img.width)
    assertEquals(raw.dataAddr(), 0L, "the source Mat must be freed when the op throws")

  test(
    "an Image-level precondition failure leaves the image usable — the checks that run before the Mat is touched"
  ):
    val other = Image.blank(16, 16)
    try
      val rejected: Seq[(String, String, Image => Image)] = Seq(
        ("blur(-1)", "blur radius cannot be negative", _.blur(-1)),
        ("scale(0)", "scale factor must be positive and finite", _.scale(0)),
        ("crop off-image", "does not fit inside 16x16", _.crop(Rect(0, 0, 99, 99))),
        ("medianBlur(0)", "medianBlur radius must be ≥ 1", _.medianBlur(0)),
        ("blend weight 1.5", "blend weight must be in [0, 1]", _.blend(other, 1.5))
      )
      for (label, fragment, call) <- rejected do
        Using.resource(Image.blank(16, 16)): img =>
          rejects(fragment)(call(img))
          assertEquals(img.width, 16, s"$label must not spend the image")
    finally other.close()
    val zeroWidth = intercept[IllegalArgumentException](Image.blank(0, 5))
    assert(zeroWidth.getMessage.contains("positive size"), zeroWidth.getMessage)
    val negativeHeight = intercept[IllegalArgumentException](Image.blank(5, -1))
    assert(negativeHeight.getMessage.contains("positive size"), negativeHeight.getMessage)

  test(
    "scalar and geometry precondition failures across Image transforms and draws preserve the receiver and native buffer"
  ):
    Using
      .Manager: use =>
        val mask = use(Image.blank(16, 16, Scalar.Black, channels = 1))
        val background = use(Image.blank(32, 32))
        val badRect = Rect(Int.MaxValue - 5, 0, 100, 10)
        val cases: Seq[(String, String, Image => Image)] = Seq(
          ("gaussianBlur even", "odd, positive kernel", _.gaussianBlur(Size(4, 4), 1.0)),
          ("gaussianBlur zero", "positive sigmaX", _.gaussianBlur(Size(0.5, 0.5))),
          ("canny aperture", "apertureSize must be 3, 5 or 7", _.canny(50, 150, apertureSize = 4)),
          ("canny NaN", "thresholds must be finite", _.canny(Double.NaN, 150)),
          ("threshold NaN", "value and maxValue must be finite", _.threshold(Double.NaN)),
          ("resizeTo 0x0", "at least 1x1 pixel", _.resizeTo(Size(0.5, 0.5))),
          ("resize 0x10", "at least 1x1 pixel", _.resize(0, 10)),
          ("rotate scale=0", "rotated scale must be finite and positive", _.rotate(15.0, scale = 0.0)),
          ("rotate NaN", "rotated degrees must be finite", _.rotate(Double.NaN, Scalar.White)),
          ("pad(-1)", "border widths cannot be negative", _.pad(-1)),
          ("border(-1)", "border widths cannot be negative", _.border(0, -1, 0, 0)),
          ("bilateralFilter NaN", "sigmas must be finite", _.bilateralFilter(sigmaColor = Double.NaN)),
          ("adaptiveThreshold blockSize", "blockSize", _.adaptiveThreshold(blockSize = 4)),
          (
            "adaptiveThreshold mode",
            "Binary or BinaryInv",
            _.adaptiveThreshold(mode = Threshold.Mode.Truncate)
          ),
          ("erode(0)", "erode radius must be ≥ 1", _.erode(0)),
          ("dilate(0)", "dilate radius must be ≥ 1", _.dilate(0)),
          ("morphology(0)", "morphologyEx radius must be ≥ 1", _.morphology(MorphOp.Open, 0)),
          ("sharpen(-1)", "sharpen amount must be finite and non-negative", _.sharpen(-1.0)),
          ("normalize NaN", "alpha and beta must be finite", _.normalize(min = Double.NaN)),
          ("stylize NaN", "stylize strength and detail must be finite", _.stylize(strength = Float.NaN)),
          (
            "sketch NaN",
            "pencilSketchBoth strength, detail and shade must be finite",
            _.sketch(shade = Float.NaN)
          ),
          ("enhance NaN", "detailEnhance strength and detail must be finite", _.enhance(detail = Float.NaN)),
          (
            "edgePreserving NaN",
            "edgePreserving strength and detail must be finite",
            _.edgePreserving(strength = Float.NaN)
          ),
          ("inpaint(0)", "inpaint radius must be finite and positive", _.inpaint(mask, 0.0)),
          (
            "seamlessCloneInto NaN",
            "seamlessCloneInto: center",
            _.seamlessCloneInto(background, mask, Point(Double.NaN, 8))
          ),
          ("gamma(0)", "gamma must be positive", _.gamma(0.0)),
          ("posterize(1)", "levels must be in [2, 256]", _.posterize(1)),
          ("saturate(-0.1)", "saturation factor must be finite and non-negative", _.saturate(-0.1)),
          ("temperature(1.5)", "temperature shift must be in [-1, 1]", _.temperature(1.5)),
          ("deskew(0)", "maxAngle must be in (0, 90]", _.deskew(0.0)),
          ("inRange inverted", "inRange needs lo <= hi", _.inRange(Scalar(0, 200, 0), Scalar(255, 100, 255))),
          ("drawRect overflow", "far edge exceeds Int range", _.drawRect(badRect)),
          ("drawCircle negative", "negative radius", _.drawCircle(Point(8, 8), -1)),
          ("drawCircle NaN", "drawCircle: center", _.drawCircle(Point(Double.NaN, 8), 2)),
          ("drawText NaN", "drawText: at", _.drawText("hi", Point(Double.NaN, 8))),
          ("drawText scale", "drawText: scale must be finite", _.drawText("hi", Point(2, 8), scale = -1.0)),
          (
            "drawContours NaN",
            "drawContours: points(0)",
            _.drawContours(Seq(Contour(Seq(Point(Double.NaN, 0), Point(1, 1)))))
          ),
          ("drawRects overflow", "far edge exceeds Int range", _.drawRects(Seq(Rect(0, 0, 4, 4), badRect)))
        )
        for (label, fragment, call) <- cases do
          Using.resource(Image.blank(16, 16)): img =>
            val raw = img.mat
            rejects(fragment)(call(img))
            assertEquals(img.width, 16, s"$label must not consume the receiver")
            assert(raw.dataAddr() != 0L, s"$label must not free the receiver's native buffer")
      .get

  test(
    "closed borrowed arguments throw IllegalStateException without consuming or releasing the receiver, and a closed receiver still fails first"
  ):
    Using
      .Manager: use =>
        val liveMask = use(Image.blank(16, 16, Scalar.Black, channels = 1))
        val liveBackground = use(Image.blank(32, 32))
        val closedMask = Image.blank(16, 16, Scalar.Black, channels = 1)
        closedMask.close()
        val closedBackground = Image.blank(32, 32)
        closedBackground.close()
        val closedOther = Image.blank(16, 16)
        closedOther.close()

        val borrowedFailures: Seq[(String, Image => Image)] = Seq(
          ("inpaint closed mask", _.inpaint(closedMask)),
          (
            "seamlessCloneInto closed background",
            _.seamlessCloneInto(closedBackground, liveMask, Point(16, 16))
          ),
          ("seamlessCloneInto closed mask", _.seamlessCloneInto(liveBackground, closedMask, Point(16, 16))),
          ("applyMask closed mask", _.applyMask(closedMask)),
          ("blend closed other", _.blend(closedOther, 0.5))
        )
        for (label, call) <- borrowedFailures do
          Using.resource(Image.blank(16, 16)): img =>
            val raw = img.mat
            intercept[IllegalStateException](call(img))
            assertEquals(img.width, 16, s"$label must not consume the receiver")
            assert(raw.dataAddr() != 0L, s"$label must not free the receiver's native buffer")

        val closedReceiverCalls: Seq[Image => Image] = Seq(
          _.inpaint(liveMask),
          _.inpaint(closedMask),
          _.seamlessCloneInto(liveBackground, liveMask, Point(16, 16)),
          _.seamlessCloneInto(closedBackground, closedMask, Point(16, 16)),
          _.applyMask(liveMask),
          _.applyMask(closedMask),
          _.blend(liveMask, 0.5),
          _.blend(closedOther, 0.5)
        )
        for call <- closedReceiverCalls do
          val closedReceiver = Image.blank(16, 16)
          closedReceiver.close()
          intercept[IllegalStateException](call(closedReceiver))
      .get

  test(
    "a failed terminal still releases: bytes with an unknown format and write into a missing directory are EncodeFailed and the image is spent"
  ):
    val img = Image.blank(8, 8)
    val raw = img.mat
    img.bytes(".notaformat").leftOrFail match
      case _: CvError.EncodeFailed => ()
      case other => fail(s"expected EncodeFailed, got $other", other)
    intercept[IllegalStateException](img.width)
    assertEquals(raw.dataAddr(), 0L, "bytes must release even when it answers Left")

    val img2 = Image.blank(8, 8)
    val raw2 = img2.mat
    val unwritable =
      suiteTempDirectory("scalacv-image-own").resolve("no-such-subdir").resolve("x.png").toString
    img2.write(unwritable).leftOrFail match
      case _: CvError.EncodeFailed => ()
      case other => fail(s"expected EncodeFailed, got $other", other)
    intercept[IllegalStateException](img2.width)
    assertEquals(raw2.dataAddr(), 0L, "write must release even when it answers Left")

  test(
    "applyMask, blend, inpaint and seamlessCloneInto borrow their arguments, which stay usable afterwards"
  ):
    // A small interior region rather than an all-white mask: inpaint and seamlessClone over a mask that covers
    // the whole source, or touches its border, is not a well-defined OpenCV input.
    def assertAlive(label: String, arg: Image)(using munit.Location): Unit =
      assertEquals(arg.width, 20, s"$label must not be consumed") // an IllegalStateException if it was
      assert(arg.mat.dataAddr() != 0L, s"$label must keep its native buffer")

    Using
      .Manager: use =>
        val mask = use(
          Image
            .blank(20, 20, Scalar.Black, channels = 1)
            .drawRect(Rect(8, 8, 4, 4), Scalar.White, Thickness.Filled)
        )
        val other = use(Image.blank(20, 20, Scalar(1, 2, 3)))
        val background = use(Image.blank(40, 40))

        Image.blank(20, 20).applyMask(mask).close()
        assertAlive("applyMask's mask", mask)

        Image.blank(20, 20).blend(other, 0.5).close()
        assertAlive("blend's other", other)

        Image.blank(20, 20).inpaint(mask).close()
        assertAlive("inpaint's mask", mask)

        Image.blank(20, 20).seamlessCloneInto(background, mask, Point(20, 20)).close()
        assertEquals(background.width, 40, "seamlessCloneInto's background must not be consumed")
        assert(background.mat.dataAddr() != 0L, "seamlessCloneInto's background must keep its native buffer")
        assertAlive("seamlessCloneInto's mask", mask)
      .get

  test(
    "an Image over an empty Mat reports isEmpty and 0×0, prints safely before and after close, and its terminals answer Left without throwing"
  ):
    val img = Image.wrap(Managed(Mat()))
    assert(img.isEmpty)
    assertEquals((img.width, img.height), (0, 0))
    assertEquals(img.size, Size(0, 0))
    assert(img.toString.startsWith("Image(0x0"), img.toString)
    intercept[CvError.NativeCall](
      img.convert(ColorConversion.BgrToGray)
    ) // cvtColor asserts on an empty source
    intercept[IllegalStateException](img.width)
    assertEquals(img.toString, "Image(<closed>)")

    // Images.encode rejects an empty Mat up front as EncodeFailed; bytes must still release the Image.
    val img2 = Image.wrap(Managed(Mat()))
    img2.bytes().leftOrFail match
      case _: CvError.EncodeFailed => ()
      case other => fail(s"expected EncodeFailed, got $other", other)
    intercept[IllegalStateException](img2.width)

    // Encoding completes before the destination is touched, so a failed encode leaves no file behind.
    val target = suiteTempDirectory("scalacv-image-own").resolve("empty.png")
    Managed.use(Mat())(m => Images.write(target.toString, m)).leftOrFail match
      case _: CvError.EncodeFailed => ()
      case other => fail(s"expected EncodeFailed, got $other", other)
    assert(!Files.exists(target), s"a failed encode must not create $target")

    val blank = Image.blank(16, 16)
    try assertEquals(blank.toString, "Image(16x16, 3ch)")
    finally blank.close()

  private def assertClosedAndFreed(label: String, handle: Option[(Image, Mat)])(using munit.Location): Unit =
    val (img, raw) = handle.orFail(label)
    intercept[IllegalStateException](img.width)
    assertEquals(raw.dataAddr(), 0L, s"$label native Mat must be freed")

  test(
    "Image.reading turns a NativeCall thrown inside the body into a Left, lets programmer errors escape, closes even after the body consumed the image, and never runs the body for an unreadable path"
  ):
    TempDirs.withTempFile("scalacv-image-own-", ".png"): png =>
      // Three channels, so equalizeHist fails inside OpenCV rather than in a precondition.
      assertEquals(Image.blank(32, 24, Scalar(30, 30, 30)).write(png), Right(()))

      var nativeSrc: Option[(Image, Mat)] = None
      var nativeBranch: Option[(Image, Mat)] = None
      val nativeErr = Image
        .reading(png): img =>
          val branch = img.copy
          nativeSrc = Some((img, img.mat))
          nativeBranch = Some((branch, branch.mat))
          img.equalizeHist
        .leftOrFail
      nativeErr match
        case e: CvError.NativeCall => assertEquals(e.operation, "equalizeHist")
        case other => fail(s"expected the body's NativeCall as a Left, got $other", other)
      assertClosedAndFreed("NativeCall source image", nativeSrc)
      assertClosedAndFreed("NativeCall copy branch", nativeBranch)

      var argSrc: Option[(Image, Mat)] = None
      var argBranch: Option[(Image, Mat)] = None
      intercept[IllegalArgumentException]:
        Image.reading(png.toString): img =>
          val branch = img.copy
          argSrc = Some((img, img.mat))
          argBranch = Some((branch, branch.mat))
          img.blur(-1)
      assertClosedAndFreed("IllegalArgumentException source image", argSrc)
      assertClosedAndFreed("IllegalArgumentException copy branch", argBranch)

      val width = Image.reading(png.toString): img =>
        val g = img.gray // spends `img`; reading's own close afterwards must be a harmless no-op
        try g.width
        finally g.close()
      assertEquals(width, Right(32))

      var ran = false
      val missing = Image.reading("/does/not/exist.png"): _ =>
        ran = true
        0
      missing.leftOrFail match
        case _: CvError.DecodeFailed => ()
        case other => fail(s"expected DecodeFailed, got $other", other)
      assert(!ran, "the body must not run when there is no image to hand it")
