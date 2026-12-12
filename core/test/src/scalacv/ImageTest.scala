package scalacv

import java.nio.file.{FileSystems, Files, Path}

import scala.util.Using

import org.opencv.core.{Core, CvType, Mat}

import scalacv.Rejects.rejects
import scalacv.TestEither.{leftOrFail, orFail}
import scalacv.vision.*

/** The high-level [[Image]] API: the fluent chain, and — the part that matters — its ownership discipline.
  *
  * The dimension checks are the easy half. The half worth testing is that a transform really spends the image
  * it was called on (so a stale handle throws rather than reading freed memory), that a query leaves it
  * alive, and that a terminal releases it. Fixtures are drawn programmatically; the repo ships no image.
  */
class ImageTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private val Width = 160
  private val Height = 120

  /** A bimodal scene with hard edges, so gray/canny/threshold have something real to work on. */
  private def scene(): Mat =
    CoreScenes.bimodal(rectGrey = 220)

  /** A fresh decodable Image from the scene, round-tripped through PNG bytes so no test shares a Mat. */
  private def sample(): Image =
    val bytes = Managed.use(scene())(Images.encode(_, ".png")).orFail
    Image.decode(bytes).orFail

  test("decode → gray → blur → canny → bytes produces a PNG and consumes the image"):
    val img = sample()
    val bytes = img.gray.blur(2).canny(80, 160).bytes(".png").orFail
    assertEquals(bytes.take(4).toSeq, TestPlatform.PngSignature)
    intercept[IllegalStateException](img.width)

  test("a transform spends the image it was called on"):
    Using
      .Manager: use =>
        val img = use(sample())
        val g = use(img.gray)
        intercept[IllegalStateException](img.width) // the source is spent
        assertEquals(g.channels, 1)
      .get

  test("blur spends the image for every non-negative radius, including the 0 identity"):
    for r <- Seq(0, 2) do
      Using
        .Manager: use =>
          val img = use(sample())
          val blurred = use(img.blur(r))
          intercept[IllegalStateException](img.width) // the source is spent even when r == 0
          assertEquals((blurred.width, blurred.height), (Width, Height)) // the handle moved, not the pixels
        .get

  test("a query borrows: the image is still usable afterwards"):
    Using.resource(sample()): img =>
      assertEquals(img.qrCodes, Seq.empty) // there is no QR code in the scene
      assertEquals(img.width, Width) // still alive after the query

  test("a terminal releases: using the image after write throws"):
    val img = sample()
    TempDirs.withTempFile("scalacv-image-", ".png"): tmp =>
      img.write(tmp.toString).orFail
      intercept[IllegalStateException](img.height)
      assert(Files.size(tmp) > 0)

  test("gray reduces to one channel; the scene starts at three"):
    Using
      .Manager: use =>
        val img = use(sample())
        assertEquals(img.channels, 3)
        val g = use(img.gray)
        assertEquals(g.channels, 1)
      .get

  test("gray converts 3- and 4-channel input by the BGR weights"):
    for channels <- Seq(3, 4) do
      val img = Image.blank(4, 4, Scalar(10, 20, 30), channels)
      Using.resource(img.gray): g =>
        intercept[IllegalStateException](img.width) // the source is spent
        assertEquals(g.channels, 1, s"$channels channels")
        assertEquals(pixel(g, 1, 1), Seq(22.0), s"$channels channels") // 0.114·10 + 0.587·20 + 0.299·30

  test("gray on 1-channel input returns an owned copy and spends the source"):
    val img = Image.blank(4, 4, Scalar(77), channels = 1)
    Using.resource(img.gray): g =>
      intercept[IllegalStateException](img.width)
      assertEquals((g.channels, pixel(g, 1, 1)), (1, Seq(77.0)))

  test("gray of gray stays one channel"):
    Using.resource(sample().gray.gray)(g => assertEquals(g.channels, 1))

  test("gray rejects 2-channel input by name and spends the source"):
    val img = Image.wrap(Managed(new Mat(4, 4, CvType.CV_8UC2)))
    rejects("2-channel")(img.gray)
    intercept[IllegalStateException](img.width)

  test("resize and scale change the dimensions"):
    Using.resource(sample().resize(80, 60)): resized =>
      assertEquals((resized.width, resized.height), (80, 60))
    Using.resource(sample().scale(0.5)): scaled =>
      assertEquals((scaled.width, scaled.height), (Width / 2, Height / 2))

  test("crop returns an independent copy of the requested size"):
    Using.resource(sample().crop(Rect(10, 10, 40, 30))): cropped =>
      assertEquals((cropped.width, cropped.height), (40, 30))

  test("crop rejects a rectangle that runs off the image"):
    Using.resource(sample()): img =>
      rejects("does not fit inside")(img.crop(Rect(0, 0, Width + 10, Height)))

  test("crop rejects zero-width or zero-height rectangles and leaves the image usable"):
    for (label, rect) <- Seq(
        "zero width" -> Rect(0, 0, 0, 10),
        "zero height" -> Rect(0, 0, 10, 0),
        "zero width and height" -> Rect(0, 0, 0, 0)
      )
    do
      Using.resource(sample()): img =>
        rejects("positive width and height")(img.crop(rect))
        assertEquals((img.width, img.height), (Width, Height), s"$label must preserve the image")

  // `x + width` and `y + height` are Int sums; a Rect admits Int.MaxValue extents, so the naive bounds check
  // wraps negative, passes, and the ROI reaches `submat`/`clone` with the JVM as the only thing left to fail.
  for (edge, rect) <- Seq(
      "x" -> Rect(Int.MaxValue, 0, 1, 1),
      "width" -> Rect(1, 0, Int.MaxValue, 1),
      "y" -> Rect(0, Int.MaxValue, 1, 1),
      "height" -> Rect(0, 1, 1, Int.MaxValue)
    )
  do
    test(s"crop rejects a rectangle whose far edge overflows Int through its $edge, before native code"):
      Using.resource(sample()): img =>
        rejects("does not fit inside")(img.crop(rect))
        assertEquals(img.width, Width) // rejected up front, so the image is still usable

  test("blank makes a canvas of the requested size and channel count"):
    Using.resource(Image.blank(50, 40, channels = 1)): one =>
      assertEquals((one.width, one.height, one.channels), (50, 40, 1))
    Using.resource(Image.blank(10, 10, channels = 4)): four =>
      assertEquals(four.channels, 4)
    rejects("channels must be 1, 3 or 4")(Image.blank(10, 10, channels = 2))

  test("an allocation OpenCV refuses is a named NativeCall, not a raw CvException"):
    val e = intercept[CvError.NativeCall](Image.blank(Int.MaxValue, Int.MaxValue))
    assert(e.getMessage.contains("Image.blank"), e.getMessage)

  test("blur and medianBlur reject a radius whose kernel side overflows, naming the radius"):
    val radius = 1 << 30 // radius * 2 + 1 wraps negative
    val ops =
      Seq[(String, Image => Image)]("blur" -> (_.blur(radius)), "medianBlur" -> (_.medianBlur(radius)))
    for (name, op) <- ops do
      Using.resource(sample()): img =>
        rejects(s"$name radius $radius")(op(img))
        assertEquals(img.width, Width) // rejected up front, so the image is still usable

  test("scale rejects a non-finite factor up front"):
    for factor <- Seq(Double.PositiveInfinity, Double.NaN) do
      Using.resource(sample()): img =>
        rejects("scale factor must be positive and finite")(img.scale(factor))
        assertEquals(img.width, Width)

  test("copy lets one image feed two independent chains"):
    Using
      .Manager: use =>
        val img = use(sample())
        val branch = use(img.copy) // independent deep copy
        val a = img.gray.bytes(".png").orFail
        val b = branch.canny(80, 160).bytes(".png").orFail
        assertEquals(a.take(4).toSeq, TestPlatform.PngSignature)
        assertEquals(b.take(4).toSeq, TestPlatform.PngSignature)
        intercept[IllegalStateException](img.width)
        intercept[IllegalStateException](branch.width)
      .get

  test("mat borrows the underlying handle without consuming the image"):
    Using.resource(sample()): img =>
      assertEquals(img.mat.rows, Height) // low-level escape hatch
      assertEquals(img.width, Width) // still owned afterwards

  test("Image.reading closes the image and returns a query result"):
    TempDirs.withTempFile("scalacv-reading-", ".png"): tmp =>
      Managed.use(scene())(Images.write(tmp.toString, _)).orFail
      val result = Image.reading(tmp.toString)(_.size)
      assertEquals(result, Right(Size(Width.toDouble, Height.toDouble)))

  test("Image.read and Image.reading Path overloads match String overloads on default and ZipFS Paths"):
    TempDirs.withTempDirectory("scalacv-image-path-"): dir =>
      val defaultFile = dir.resolve("scene.png")
      Managed.use(scene())(Images.write(defaultFile, _)).orFail

      Using.resource(Image.read(defaultFile).orFail): img =>
        assertEquals((img.width, img.height, img.channels), (Width, Height, 3))
      Using.resource(Image.read(defaultFile, ImreadFlags.Grayscale).orFail): grey =>
        assertEquals((grey.width, grey.height, grey.channels), (Width, Height, 1))
      assertEquals(
        Image.reading(defaultFile, ImreadFlags.Grayscale)(img => (img.width, img.height, img.channels)),
        Right((Width, Height, 1))
      )

      val zip = dir.resolve("archive.zip")
      Using.resource(FileSystems.newFileSystem(zip, java.util.Map.of("create", "true"))): zipFs =>
        val zipFile = zipFs.getPath("/inside", "scene.png")
        Files.createDirectories(zipFile.getParent)
        assert(!Files.exists(Path.of(zipFile.toString)), "zip entry must not exist on default filesystem")
        Using.resource(sample())(_.write(zipFile).orFail)

        Using.resource(Image.read(zipFile).orFail): img =>
          assertEquals((img.width, img.height, img.channels), (Width, Height, 3))
        Using.resource(Image.read(zipFile, ImreadFlags.Grayscale).orFail): grey =>
          assertEquals((grey.width, grey.height, grey.channels), (Width, Height, 1))
        assertEquals(
          Image.reading(zipFile, ImreadFlags.Grayscale)(img => (img.width, img.height, img.channels)),
          Right((Width, Height, 1))
        )

        val missingZip = zipFs.getPath("/inside", "missing.png")
        for err <- Seq(
            Image.read(missingZip).leftOrFail,
            Image.read(missingZip, ImreadFlags.Grayscale).leftOrFail,
            Image.reading(missingZip, ImreadFlags.Grayscale)(_ => fail("body must not run")).leftOrFail
          )
        do
          err match
            case CvError.DecodeFailed(path, _) => assertEquals(path, missingZip.toString)
            case other => fail(s"expected DecodeFailed, got $other", other)

  test("Image.read and Image.reading Path overloads match String DecodeFailed on a missing path"):
    val missing = Path.of("/does/not/exist/scalacv-image.png")
    val missingStr = missing.toString
    val e = Image.read(missingStr).leftOrFail
    assert(e.getMessage.contains(missingStr), e.getMessage)
    assertEquals(Image.read(missing).leftOrFail, e)
    assertEquals(
      Image.read(missing, ImreadFlags.Grayscale).leftOrFail,
      Image.read(missingStr, ImreadFlags.Grayscale).leftOrFail
    )
    var ran = false
    val readingErr = Image.reading(missing, ImreadFlags.Grayscale) { _ => ran = true; 0 }.leftOrFail
    assert(!ran, "reading body must not run when the Path does not exist")
    assertEquals(readingErr, Image.reading(missingStr, ImreadFlags.Grayscale)(_ => 0).leftOrFail)

  test("managed hands the Mat over and spends the image"):
    val img = sample()
    val handed = img.managed
    intercept[IllegalStateException](img.width) // spent
    handed.use(m => assertEquals(m.rows, Height)) // still a live Mat

  // -- the expanded operation set ------------------------------------------------------------------

  private def dims(img: Image): (Int, Int, Int) =
    try (img.width, img.height, img.channels)
    finally img.close()

  test("flip preserves the dimensions"):
    assertEquals(dims(sample().flip(Flip.Horizontal)), (Width, Height, 3))

  test("a quarter-turn rotation swaps width and height"):
    assertEquals(dims(sample().rotate(Rotation.Clockwise)), (Height, Width, 3))

  test("an arbitrary rotation expands the canvas so nothing is clipped"):
    val r = sample().rotate(45.0)
    try
      assert(r.width > Width && r.height > Height, s"expected an expanded canvas, got ${r.width}x${r.height}")
    finally r.close()

  test("an arbitrary rotation with a fill colour paints the exposed corners in it"):
    Using.resource(Image.blank(40, 40, Scalar(128, 128, 128)).rotate(45.0, Scalar.White)): r =>
      assert(r.width > 40 && r.height > 40, s"expected an expanded canvas, got ${r.width}x${r.height}")
      assertEquals(r.mat.get(0, 0).toSeq, Seq(255.0, 255.0, 255.0))

  test("pad and border grow the image by the requested widths"):
    assertEquals(dims(sample().pad(10)), (Width + 20, Height + 20, 3))
    assertEquals(
      dims(sample().border(top = 5, bottom = 10, left = 0, right = 20)),
      (Width + 20, Height + 15, 3)
    )

  test("median and bilateral blur preserve shape"):
    assertEquals(dims(sample().medianBlur(1)), (Width, Height, 3))
    assertEquals(dims(sample().bilateralFilter()), (Width, Height, 3))

  test("adaptive threshold yields a single-channel binary image"):
    assertEquals(dims(sample().gray.adaptiveThreshold()), (Width, Height, 1))

  test("morphology preserves shape"):
    assertEquals(dims(sample().erode()), (Width, Height, 3))
    assertEquals(dims(sample().dilate(radius = 2)), (Width, Height, 3))
    assertEquals(dims(sample().morphology(MorphOp.Open)), (Width, Height, 3))
    assertEquals(
      dims(sample().morphology(MorphOp.Close, radius = 2, shape = MorphShape.Ellipse)),
      (Width, Height, 3)
    )

  test("invert, adjust, sharpen and normalize preserve shape"):
    assertEquals(dims(sample().invert), (Width, Height, 3))
    assertEquals(dims(sample().adjust(brightness = 40, contrast = 1.2)), (Width, Height, 3))
    assertEquals(dims(sample().sharpen()), (Width, Height, 3))
    assertEquals(dims(sample().normalize()), (Width, Height, 3))

  test("invert maps every channel to 255 - v"):
    Using.resource(Image.blank(3, 2, Scalar(10, 20, 30)).invert): inverted =>
      assertEquals(pixel(inverted, 2, 1), Seq(245.0, 235.0, 225.0))

  test("toHsv keeps three channels; channel extracts one"):
    assertEquals(dims(sample().toHsv), (Width, Height, 3))
    assertEquals(dims(sample().channel(0)), (Width, Height, 1))

  test("inRange produces a single-channel mask of the same size"):
    assertEquals(dims(sample().toHsv.inRange(Scalar(0, 0, 0), Scalar(180, 255, 255))), (Width, Height, 1))

  test("applyMask keeps the shape; blend combines two same-size images"):
    val mask = sample().toHsv.inRange(Scalar(0, 0, 0), Scalar(180, 255, 255)) // all-pass mask
    try assertEquals(dims(sample().applyMask(mask)), (Width, Height, 3))
    finally mask.close()
    val other = sample() // borrowed by blend, so this test owns and closes it
    try assertEquals(dims(sample().blend(other, 0.5)), (Width, Height, 3))
    finally other.close()

  test("applyMask keeps the pixels under the mask and blacks out the rest"):
    val leftHalf =
      Image.blank(4, 2, Scalar.Black, channels = 1).drawRect(Rect(0, 0, 2, 2), Scalar.White, Thickness.Filled)
    try
      val kept = Image.blank(4, 2, Scalar(10, 20, 30)).applyMask(leftHalf)
      try
        assertEquals(pixel(kept, 1, 1), Seq(10.0, 20.0, 30.0), "under the mask")
        assertEquals(pixel(kept, 2, 0), Seq(0.0, 0.0, 0.0), "outside the mask")
      finally kept.close()
    finally leftHalf.close()

  test("channel(i) carries exactly the i-th channel's values"):
    for (index, expected) <- Seq((0, 10.0), (1, 20.0), (2, 30.0)) do
      val plane = Image.blank(3, 2, Scalar(10, 20, 30)).channel(index)
      try assertEquals(pixel(plane, 2, 1), Seq(expected), s"channel $index")
      finally plane.close()

  test("extractChannel rejects an index past the last channel and a negative one, naming the index"):
    Managed.use(Mat(2, 2, CvType.CV_8UC3)): m =>
      for index <- Seq(3, -1) do rejects(s"channel $index")(m.extractChannel(index))

  test("inRange lights only the pixels whose every channel lies inside the bounds"):
    val scene = Image
      .blank(4, 2, Scalar(10, 20, 30))
      .drawRect(Rect(0, 0, 2, 2), Scalar(200, 150, 100), Thickness.Filled)
    val mask = scene.inRange(Scalar(100, 100, 100), Scalar(255, 255, 255))
    try
      assertEquals(pixel(mask, 1, 0), On, "inside the bounds")
      assertEquals(pixel(mask, 2, 1), Off, "below the lower bound")
      assertEquals(lit(mask), 4)
    finally mask.close()

  test("a full expanded pipeline chains and writes without leaking"):
    val img = sample()
    val bytes =
      img.gray.medianBlur(1).adaptiveThreshold().morphology(MorphOp.Open).invert.bytes(".png").orFail
    assertEquals(bytes.take(4).toSeq, TestPlatform.PngSignature)
    intercept[IllegalStateException](img.width)

  // -- pixel-level effects: where a marked pixel lands, what the documented formulas produce -------
  //
  // The dimension checks above cannot tell a flip from its transpose or `adjust` from its argument swap.
  // These fixtures are a single marked pixel or a flat integral colour, so every expected value is exact by
  // definition of the op — lossless moves, integer arithmetic, binary morphology — on every build.

  /** The channels at (x, y). `Mat.get` is row-major, so the arguments swap on the way in. */
  private def pixel(img: Image, x: Int, y: Int): Seq[Double] = img.mat.get(y, x).toIndexedSeq

  /** The count of non-zero pixels of a single-channel image, which it then releases. */
  private def lit(img: Image): Int =
    try Core.countNonZero(img.mat)
    finally img.close()

  private val On = Seq(255.0)
  private val Off = Seq(0.0)

  /** A 4×3 single-channel canvas whose only white pixel is (x = 0, y = 0). */
  private def marked(): Image =
    Image.blank(4, 3, Scalar.Black, channels = 1).drawRect(Rect(0, 0, 1, 1), Scalar.White, Thickness.Filled)

  test("flip mirrors the marked pixel across the axis its name promises"):
    for (how, x, y) <- Seq((Flip.Horizontal, 3, 0), (Flip.Vertical, 0, 2), (Flip.Both, 3, 2)) do
      Using.resource(marked().flip(how)): flipped =>
        assertEquals(pixel(flipped, x, y), On, s"$how")
        assertEquals(lit(flipped), 1, s"$how must move the pixel, not copy it")

  test("a quarter-turn carries the marked corner clockwise to top-right, counter-clockwise to bottom-left"):
    val cases = Seq(
      (Rotation.Clockwise, (3, 4), 2, 0),
      (Rotation.CounterClockwise, (3, 4), 0, 3),
      (Rotation.Half, (4, 3), 3, 2)
    )
    for (rotation, size, x, y) <- cases do
      Using.resource(marked().rotate(rotation)): turned =>
        assertEquals((turned.width, turned.height), size, s"$rotation")
        assertEquals(pixel(turned, x, y), On, s"$rotation")
        assertEquals(lit(turned), 1, s"$rotation must move the pixel, not copy it")

  test("blend weights this image by `weight` and the borrowed other by its complement"):
    Using
      .Manager: use =>
        val a = use(Image.blank(8, 8, Scalar(100, 100, 100)))
        val b = use(Image.blank(8, 8, Scalar(200, 200, 200)))
        for (weight, expected) <- Seq((0.25, 175.0), (1.0, 100.0), (0.0, 200.0)) do
          val mixed = a.copy.blend(b, weight)
          try assertEquals(pixel(mixed, 4, 4), Seq(expected, expected, expected), s"weight $weight")
          finally mixed.close()
        assertEquals(b.width, 8) // borrowed by every blend, never consumed
      .get

  test("adjust scales by contrast and offsets by brightness; invert is 255 - v"):
    Using.resource(Image.blank(8, 8, Scalar(100, 100, 100))): flat =>
      val adjusted = flat.copy.adjust(brightness = 10, contrast = 2)
      // The transpose, 100 · 10 + 2, would saturate to 255, so 210 proves the arguments reached OpenCV in order.
      try assertEquals(pixel(adjusted, 4, 4), Seq(210.0, 210.0, 210.0))
      finally adjusted.close()
      val inverted = flat.copy.invert
      try assertEquals(pixel(inverted, 4, 4), Seq(155.0, 155.0, 155.0))
      finally inverted.close()

  private val Backdrop = Seq(1.0, 2.0, 3.0)
  private val RedPixel = Seq(0.0, 0.0, 255.0)

  /** A 20×10 BGR scene on a `Backdrop` background with a red block over x 12..16, y 4..6. */
  test("negative brightness saturates at zero rather than reflecting"):
    val image = Image.blank(2, 2, Scalar(10, 10, 10)).adjust(brightness = -20)
    try assertEquals(image.mat.get(0, 0).toSeq, Seq(0.0, 0.0, 0.0))
    finally image.close()

  test("adjust rejects non-finite brightness or contrast and leaves the image usable"):
    for bad <- Seq(Double.NaN, Double.PositiveInfinity, Double.NegativeInfinity) do
      for (label, op) <- Seq[(String, Image => Image)](
          s"brightness=$bad" -> (_.adjust(brightness = bad)),
          s"contrast=$bad" -> (_.adjust(contrast = bad))
        )
      do
        Using.resource(sample()): img =>
          rejects("adjust")(op(img))
          assertEquals((img.width, img.height), (Width, Height), s"$label must preserve the image")

  private def blockScene(): Image =
    Image.blank(20, 10, Scalar(1, 2, 3)).drawRect(Rect(12, 4, 5, 3), Scalar.Red, Thickness.Filled)

  test("crop copies exactly the requested window, and the copy outlives the spent parent"):
    val parent = blockScene()
    val window = parent.crop(Rect(11, 3, 7, 5)) // the red block with a one-pixel backdrop margin
    try
      intercept[IllegalStateException](parent.width)
      assertEquals((window.width, window.height), (7, 5))
      assertEquals(pixel(window, 0, 0), Backdrop)
      assertEquals(pixel(window, 1, 1), RedPixel)
      assertEquals(pixel(window, 5, 3), RedPixel)
      assertEquals(pixel(window, 6, 4), Backdrop)
    finally window.close()

  test("crop accepts a rectangle flush with every edge and rejects one a single pixel past it"):
    val whole = blockScene().crop(Rect(0, 0, 20, 10))
    try
      assertEquals((whole.width, whole.height), (20, 10))
      assertEquals(pixel(whole, 12, 4), RedPixel)
      assertEquals(pixel(whole, 11, 4), Backdrop)
    finally whole.close()
    val corner = blockScene().crop(Rect(19, 9, 1, 1))
    try assertEquals((corner.width, corner.height, pixel(corner, 0, 0)), (1, 1, Backdrop))
    finally corner.close()
    Using.resource(blockScene()): img =>
      rejects("does not fit inside")(img.crop(Rect(16, 0, 5, 10))) // x + width = 21
      rejects("does not fit inside")(img.crop(Rect(0, 8, 20, 3))) // y + height = 11
      assertEquals(img.width, 20) // rejected up front, so the image is still usable

  test("pad honours BorderType.Wrap, tiling the opposite edge in"):
    val stripe = Image
      .blank(4, 2, Scalar.Black, channels = 1)
      .drawRect(Rect(3, 0, 1, 2), Scalar.White, Thickness.Filled) // only the right column is white
    val padded = stripe.pad(1, BorderType.Wrap)
    try
      assertEquals((padded.width, padded.height), (6, 4))
      assertEquals(pixel(padded, 0, 1), On) // left pad: the source's white right column
      assertEquals(pixel(padded, 4, 1), On) // that source column, shifted by the pad
      assertEquals(pixel(padded, 5, 1), Off) // right pad: the source's black left column
      assertEquals(pixel(padded, 4, 0), On) // top pad: the source's bottom row, same column
    finally padded.close()

  test("rotated honours BorderType.Wrap, the one mode the filters reject, by tiling the corners"):
    val flat = Image.blank(8, 8, Scalar(10, 20, 30))
    try
      flat.mat
        .rotated(30.0, border = BorderType.Wrap, color = Scalar.Red)
        .use: m =>
          // Every tile of a flat source is the same colour, so the exposed corner is that colour if Wrap reached
          // warpAffine — and red if it fell back to the constant fill.
          assertEquals(m.get(0, 0).toSeq, Seq(10.0, 20.0, 30.0))
    finally flat.close()

  test("border rejects a negative width by name"):
    Using.resource(Image.blank(4, 4)): img =>
      rejects("negative")(img.border(-1, 0, 0, 0))

  /** A 40×20 BGR scene on a flat colour with a white block, for the arbitrary-angle rotations. */
  private def wide(): Image =
    Image.blank(40, 20, Scalar(10, 20, 30)).drawRect(Rect(5, 5, 10, 8), Scalar.White, Thickness.Filled)

  test("an arbitrary-angle rotate sizes its canvas by the rotated bounding box"):
    assertEquals(dims(wide().rotate(90.0)), (20, 40, 3))
    assertEquals(dims(wide().rotate(0.0)), (40, 20, 3))
    assertEquals(dims(wide().rotate(0.0, scale = 2.0)), (80, 40, 3))

  test("rotate by 0° leaves every pixel where it was"):
    Using.Manager { use =>
      val src = use(wide())
      val same = use(src.copy.rotate(0.0))
      assert(Core.norm(src.mat, same.mat, Core.NORM_INF) <= 1.0)
    }.get

  test("an arbitrary rotation centres the source on the canvas and fills the exposed corners"):
    val src = wide()
    val turned = src.mat.rotated(45.0, color = Scalar.Red)
    try
      turned.use: m =>
        assertEquals(m.get(0, 0).toSeq, RedPixel) // the canvas corner lies outside the rotated source
        assertEquals(m.get(m.rows / 2, m.cols / 2).toSeq, Seq(10.0, 20.0, 30.0)) // the source's flat centre
    finally src.close()

  test("rotate rejects a non-positive scale"):
    Using.resource(wide()): img =>
      rejects("rotated scale must be finite and positive")(img.rotate(10.0, scale = 0))

  /** A 5×3 single-channel image whose every pixel holds a distinct value, so a shifted rotation shows. */
  private def distinct(): Image =
    val mat = new Mat(3, 5, CvType.CV_8UC1)
    mat.put(0, 0, Array.tabulate[Byte](15)(i => (10 * (i + 1)).toByte)): Unit
    Image.wrap(Managed(mat))

  test("an exact quarter or half turn by degrees equals the lossless Rotation pixel for pixel"):
    val cases = Seq(90.0 -> Rotation.CounterClockwise, -90.0 -> Rotation.Clockwise, 180.0 -> Rotation.Half)
    for (degrees, rotation) <- cases do
      Using.Manager { use =>
        val byDegrees = use(distinct().rotate(degrees))
        val lossless = use(distinct().rotate(rotation))
        assertEquals((byDegrees.width, byDegrees.height), (lossless.width, lossless.height), s"$degrees")
        assertEquals(Core.norm(byDegrees.mat, lossless.mat, Core.NORM_INF), 0.0, s"$degrees")
      }.get

  /** An 11×11 single-channel canvas with a lone white pixel at (5, 5). */
  private def dot(): Image =
    Image.blank(11, 11, Scalar.Black, channels = 1).drawRect(Rect(5, 5, 1, 1), Scalar.White, Thickness.Filled)

  test("dilate grows a lone pixel into the (2r + 1)-square its radius names"):
    Using.resource(dot().dilate(radius = 1)): grown =>
      assertEquals(pixel(grown, 4, 4), On) // the block's top-left corner
      assertEquals(pixel(grown, 3, 3), Off) // just outside it
      assertEquals(lit(grown), 9)
    assertEquals(lit(dot().dilate(radius = 2)), 25)

  test("dilate repeats its kernel per iteration: two radius-1 passes grow a lone pixel into a 5x5 block"):
    Using.resource(dot()): source =>
      source.mat.dilate(radius = 1, iterations = 2).use(grown => assertEquals(Core.countNonZero(grown), 25))

  test("MorphShape.Cross reaches only the four neighbours"):
    assertEquals(lit(dot().dilate(1, MorphShape.Cross)), 5)

  test("erode and Open remove a lone pixel; Gradient leaves its dilation"):
    assertEquals(lit(dot().erode(radius = 1)), 0)
    assertEquals(lit(dot().morphology(MorphOp.Open, 1)), 0)
    assertEquals(lit(dot().morphology(MorphOp.Gradient, 1)), 9)

  /** An 8×8 single-channel canvas at 100 everywhere: its local mean is 100, so `c` alone decides the sign. */
  private def flat(): Image = Image.blank(8, 8, Scalar(100), channels = 1)

  test("adaptiveThreshold's reordered parameters reach OpenCV intact: c is subtracted and mode flips"):
    for method <- AdaptiveMethod.values do
      assertEquals(lit(flat().adaptiveThreshold(blockSize = 3, c = 2, method = method)), 64, s"$method")
      assertEquals(lit(flat().adaptiveThreshold(blockSize = 3, c = -2, method = method)), 0, s"$method")
      assertEquals(
        lit(
          flat().adaptiveThreshold(
            blockSize = 3,
            c = 2,
            method = method,
            mode = Threshold.Mode.BinaryInv
          )
        ),
        0,
        s"$method"
      )

  test("adaptiveThreshold rejects an even or sub-3 blockSize by name"):
    for blockSize <- Seq(4, 1) do
      Using.resource(flat()): img =>
        rejects("blockSize")(img.adaptiveThreshold(blockSize = blockSize))
