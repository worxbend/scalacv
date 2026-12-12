package scalacv

import scala.util.Using

import org.opencv.core as cv
import org.opencv.core.{CvType, Mat}
import org.opencv.imgproc.Imgproc

/** The photo-filter library: tone/colour effects, colormaps, the photo module, and the Filter catalog. */
class FiltersTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  /** A small colourful scene (needed 8-bit 3-channel for the photo/stylisation filters). */
  private def sample(): Image =
    val m = Mat(80, 100, CvType.CV_8UC3, cv.Scalar(60, 90, 140))
    Cleanup.releasingOnFailure(m.release()):
      Imgproc.rectangle(m, cv.Point(15, 15), cv.Point(45, 45), cv.Scalar(40, 200, 60), -1)
      Imgproc.circle(m, cv.Point(70, 40), 18, cv.Scalar(220, 80, 60), -1)
      Image.wrap(Managed(m))

  /** How far apart a pixel's channels may be and it still counts as grey. */
  private val GreyTolerance = 6.0

  /** Whether the channels of a BGR pixel `p` agree to within [[GreyTolerance]]. */
  private def isGrey(p: Array[Double]): Boolean =
    math.abs(p(0) - p(1)) < GreyTolerance && math.abs(p(1) - p(2)) < GreyTolerance

  test("saturate(0) produces a grey (channels equal)"):
    val grey = Image.blank(40, 40, Scalar(0, 0, 255)).saturate(0) // pure red → grey
    try
      val p = grey.mat.get(20, 20)
      assert(isGrey(p), s"expected grey, got ${p.toList}")
    finally grey.close()

  test("temperature warms toward red and cools toward blue"):
    val warm = Image.blank(30, 30, Scalar(128, 128, 128)).temperature(0.8)
    try assert(warm.mat.get(15, 15)(2) > warm.mat.get(15, 15)(0), "warm: red > blue")
    finally warm.close()
    val cool = Image.blank(30, 30, Scalar(128, 128, 128)).temperature(-0.8)
    try assert(cool.mat.get(15, 15)(0) > cool.mat.get(15, 15)(2), "cool: blue > red")
    finally cool.close()

  test("a colormap turns a grey value into a colour"):
    val heat = Image.blank(40, 40, Scalar(200, 200, 200), channels = 1).colorMap(Colormap.Jet)
    try
      assertEquals(heat.channels, 3)
      val p = heat.mat.get(20, 20)
      assert(!isGrey(p), s"colormap should be colourful, got ${p.toList}")
    finally heat.close()

  test("posterize collapses to the requested levels"):
    val bright = Image.blank(20, 20, Scalar(200, 200, 200)).posterize(2)
    try assert(bright.mat.get(10, 10)(0) > 200, "200 → top level")
    finally bright.close()
    val dark = Image.blank(20, 20, Scalar(100, 100, 100)).posterize(2)
    try assert(dark.mat.get(10, 10)(0) < 55, "100 → bottom level")
    finally dark.close()

  test("gamma < 1 darkens the mid-tones"):
    Using.Manager { use =>
      val original = use(Image.blank(20, 20, Scalar(128, 128, 128)))
      val darker = use(Image.blank(20, 20, Scalar(128, 128, 128)).gamma(0.5))
      val before = original.mat.get(10, 10)(0)
      val after = darker.mat.get(10, 10)(0)
      assert(after < before, s"gamma 0.5 should darken $before, got $after")
    }.get

  test("sepia and emboss run on a 3-channel image"):
    val s = sample().sepia
    try assertEquals(s.channels, 3)
    finally s.close()
    val e = sample().emboss
    try assertEquals((e.width, e.height, e.channels), (100, 80, 3))
    finally e.close()

  test("sepia maps a flat grey through the sepia matrix, row by output channel"):
    // The rows of the matrix in Effects.sepia, one per output channel in BGR order; each weighs the input's
    // (B, G, R). A flat grey g therefore lands at g times the row sum, saturated to 8 bits.
    val sepiaRows = Seq(Seq(0.131, 0.534, 0.272), Seq(0.168, 0.686, 0.349), Seq(0.189, 0.769, 0.393))
    val grey = 100.0
    Using.resource(Image.blank(20, 20, Scalar(grey, grey, grey)).sepia): toned =>
      val actual = toned.mat.get(10, 10).toSeq
      for (row, channel) <- sepiaRows.zipWithIndex do
        val expected = math.min(255.0, math.round(grey * row.sum).toDouble)
        assertEqualsDouble(actual(channel), expected, 1.0, s"channel $channel of ${actual.toList}")

  test("emboss leaves a flat image unchanged inside, because its kernel sums to one"):
    // Effects.emboss: -2 -1 0 / -1 1 1 / 0 1 2, which sums to 1, so a constant neighbourhood is a fixed point.
    Using.resource(Image.blank(20, 20, Scalar(100, 100, 100)).emboss): embossed =>
      for (row, col) <- Seq((5, 5), (10, 10), (14, 7)) do
        assertEquals(embossed.mat.get(row, col).toSeq, Seq(100.0, 100.0, 100.0), s"pixel ($row, $col)")

  test("sepia, temperature, saturate and gamma reject a grey input with a named precondition"):
    // A grey (or float) input used to die inside OpenCV as CvError.NativeCall; a wrong-type input is a
    // programmer error, so each op names itself in an IllegalArgumentException before any native call.
    val calls: Seq[(String, Image => Image)] = Seq(
      "sepia" -> (_.sepia),
      "temperature" -> (_.temperature(0.5)),
      "saturate" -> (_.saturate(1.5)),
      "gamma" -> (_.gamma(2.2))
    )
    for (op, call) <- calls do
      val grey = Image.blank(20, 20, Scalar(128, 128, 128), channels = 1)
      val e = intercept[IllegalArgumentException](call(grey).close())
      assert(e.getMessage.contains(op), s"the failure must name $op, got: ${e.getMessage}")
      grey.close() // close is idempotent; the rejected transform already released it

  test("pencilSketchBoth returns both the colour and the grey sketch, each with its channel count"):
    Using.Manager { use =>
      val img = use(sample())
      val pair = use(img.mat.pencilSketchBoth()) // borrows img's Mat; img stays alive
      assertEquals(pair.colour.get.`type`(), CvType.CV_8UC3, "the colour sketch keeps 3 channels")
      assertEquals(pair.grey.get.`type`(), CvType.CV_8UC1, "the grey sketch is single-channel")
      assertEquals(pair.colour.get.size(), img.mat.size())
      assertEquals(pair.grey.get.size(), img.mat.size())
      assertNotEquals(pair.colour.get.dataAddr(), pair.grey.get.dataAddr(), "two independent outputs")
      assert(pair.color eq pair.colour, "`color` is the preferred spelling of the same handle, not a copy")
    }.get

  test("closing a PencilSketchPair releases both plates, and a second close is a no-op"):
    Using.resource(sample()): img =>
      val pair = img.mat.pencilSketchBoth()
      pair.close()
      assert(pair.colour.isReleased, "close must release the colour plate")
      assert(pair.grey.isReleased, "close must release the grey plate")
      pair.close()

  test("the photo-module effects reject a grey image as a named precondition, not a native failure"):
    val effects: Seq[(String, Image => Image)] = Seq(
      "stylize" -> (_.stylize()),
      "pencilSketchBoth" -> (_.sketch()),
      "detailEnhance" -> (_.enhance()),
      "edgePreserving" -> (_.edgePreserving())
    )
    for (op, effect) <- effects do
      val grey = Image.blank(16, 16, Scalar(128), channels = 1)
      try
        val e = intercept[IllegalArgumentException](effect(grey).close())
        assert(e.getMessage.contains(op) && e.getMessage.contains("CV_8UC3"), e.getMessage)
      finally grey.close()
    Managed.use(Mat(16, 16, CvType.CV_8UC1)): grey =>
      val e = intercept[IllegalArgumentException]:
        val pair = grey.pencilSketchBoth()
        Cleanup.releaseAll(Seq(pair.colour, pair.grey))(_.release())
      assert(e.getMessage.contains("pencilSketchBoth"), e.getMessage)

  test("the tone effects reject an out-of-range parameter, naming the value"):
    Managed.use(Mat(4, 4, CvType.CV_8UC3)): colour =>
      val rejected: Seq[(String, () => Managed[Mat])] = Seq(
        "0.0" -> (() => colour.gamma(0)),
        "-1.0" -> (() => colour.gamma(-1)),
        "1" -> (() => colour.posterize(1)),
        "257" -> (() => colour.posterize(257)),
        "-0.1" -> (() => colour.saturate(-0.1)),
        "1.5" -> (() => colour.temperature(1.5)),
        "-1.5" -> (() => colour.temperature(-1.5))
      )
      for (value, op) <- rejected do
        val e = intercept[IllegalArgumentException](op().release())
        assert(e.getMessage.endsWith(value), e.getMessage)

  test("gamma, saturate and sharpen reject +Infinity, naming the value"):
    Managed.use(Mat(4, 4, CvType.CV_8UC3)): colour =>
      val rejected: Seq[(String, () => Managed[Mat])] = Seq(
        "gamma" -> (() => colour.gamma(Double.PositiveInfinity)),
        "saturation" -> (() => colour.saturate(Double.PositiveInfinity)),
        "sharpen" -> (() => colour.sharpen(Double.PositiveInfinity))
      )
      for (op, call) <- rejected do
        val e = intercept[IllegalArgumentException](call().release())
        assert(e.getMessage.contains(op) && e.getMessage.endsWith("Infinity"), e.getMessage)

  test("photo-module effects reject NaN and Infinity, naming the op and preserving the Mat"):
    val nonFinite = Seq(Float.NaN, Float.PositiveInfinity, Float.NegativeInfinity)
    Managed.use(Mat(4, 4, CvType.CV_8UC3)): colour =>
      val beforeAddr = colour.dataAddr()
      for bad <- nonFinite do
        val calls: Seq[(String, () => Unit)] = Seq(
          "stylize" -> (() => colour.stylize(strength = bad).release()),
          "stylize" -> (() => colour.stylize(detail = bad).release()),
          "pencilSketchBoth" -> (() => colour.pencilSketch(strength = bad).release()),
          "pencilSketchBoth" -> (() => colour.pencilSketch(detail = bad).release()),
          "pencilSketchBoth" -> (() => colour.pencilSketch(shade = bad).release()),
          "pencilSketchBoth" -> (() => colour.pencilSketchBoth(strength = bad).close()),
          "pencilSketchBoth" -> (() => colour.pencilSketchBoth(detail = bad).close()),
          "pencilSketchBoth" -> (() => colour.pencilSketchBoth(shade = bad).close()),
          "detailEnhance" -> (() => colour.detailEnhance(strength = bad).release()),
          "detailEnhance" -> (() => colour.detailEnhance(detail = bad).release()),
          "edgePreserving" -> (() => colour.edgePreserving(strength = bad).release()),
          "edgePreserving" -> (() => colour.edgePreserving(detail = bad).release())
        )
        for (op, call) <- calls do
          val e = intercept[IllegalArgumentException](call())
          assert(e.getMessage.contains(op), s"expected $op in ${e.getMessage}")
          assert(!colour.empty() && colour.dataAddr() == beforeAddr, s"$op with $bad must preserve Mat")

  test("edgePreserving flattens noise inside a region while keeping the edge between regions"):
    def spread(img: Image): Double =
      Managed.scope: own =>
        val region = own(img.mat.submat(5, 55, 5, 25))
        val mean = own(cv.MatOfDouble())
        val stddev = own(cv.MatOfDouble())
        cv.Core.meanStdDev(region, mean, stddev)
        stddev.get(0, 0)(0)
    Using.Manager { use =>
      val m = Mat(60, 60, CvType.CV_8UC3, cv.Scalar(60, 60, 60))
      val noisy = use(
        Cleanup.releasingOnFailure(m.release()):
          Imgproc.rectangle(m, cv.Point(30, 0), cv.Point(60, 60), cv.Scalar(200, 200, 200), -1)
          Managed.use(Mat(60, 60, CvType.CV_8UC3)): noise =>
            cv.Core.setRNGSeed(4242) // a fixed seed, so a failure reproduces on the same noise
            cv.Core.randu(noise, 0, 40)
            cv.Core.add(m, noise, m)
          Image.wrap(Managed(m))
      )
      val before = spread(noisy)
      val smoothed = use(noisy.edgePreserving())
      val after = spread(smoothed)
      assert(after < before * 0.7, s"noise spread $after not well below $before")
      val dark = smoothed.mat.get(30, 10)(0)
      val bright = smoothed.mat.get(30, 50)(0)
      assert(bright - dark > 100, s"the edge between the regions was smeared: dark $dark, bright $bright")
    }.get

  test("inpaint fills a masked hole from its surroundings"):
    val holed = Image
      .blank(60, 60, Scalar(255, 255, 255))
      .drawRect(Rect(25, 25, 10, 10), Scalar.Black, Thickness.Filled)
    val mask = Image
      .blank(60, 60, Scalar.Black, channels = 1)
      .drawRect(Rect(25, 25, 10, 10), Scalar.White, Thickness.Filled)
    try
      val fixed = holed.inpaint(mask)
      try
        assert(
          fixed.mat.get(30, 30)(0) > 200,
          s"the hole should be filled white, got ${fixed.mat.get(30, 30).toList}"
        )
      finally fixed.close()
    finally mask.close()

  test("seamlessCloneInto pastes the object's structure into a background-sized composite"):
    Using.Manager { use =>
      // Poisson blending carries gradients, not colours: a flat object would vanish into the background,
      // so the object gets a dark square whose edges must survive the paste.
      val obj = use(
        Image
          .blank(30, 30, Scalar(40, 60, 220))
          .drawRect(Rect(10, 10, 10, 10), Scalar(10, 10, 10), Thickness.Filled)
      )
      val mask = use(Image.blank(30, 30, Scalar.White, channels = 1))
      val background = use(Image.blank(120, 120, Scalar(180, 180, 180)))
      val backgroundHash = PixelHash.of(background)
      val out = use(obj.seamlessCloneInto(background, mask, Point(60, 60)))
      assertEquals((out.width, out.height), (120, 120))
      val pasted = out.mat.get(60, 60).toList // the dark square's centre, in background coordinates
      assert(pasted.exists(c => math.abs(c - 180) > 20), s"the object's structure is missing: $pasted")
      assertEquals(out.mat.get(5, 5).toList, List(180.0, 180.0, 180.0), "a far pixel must stay background")
      assertEquals(PixelHash.of(background), backgroundHash, "the borrowed background must be left unchanged")
      assertEquals(
        (background.width, background.height),
        (120, 120),
        "the borrowed background must stay open"
      )
    }.get

  test("every built-in filter applies without error"):
    for f <- Filter.all do
      val out = sample().filter(f)
      try
        assert(out.width == 100 && out.height == 80, s"filter ${f.name} changed the size unexpectedly")
        assertEquals(out.channels, 3, f.name)
      finally out.close()

  test("filters compose with andThen"):
    val combo = Filter.sepia.andThen(Filter.sharpen)
    assert(combo.name.contains("sepia") && combo.name.contains("sharpen"))
    val out = sample().filter(combo)
    try assertEquals(out.channels, 3)
    finally out.close()

  test("andThen runs this filter before the next one"):
    val seen = Seq.newBuilder[String]
    def recording(name: String): Filter = Filter(name): image =>
      seen += name
      image
    val out = sample().filter(recording("a").andThen(recording("b")))
    try assertEquals(seen.result(), Seq("a", "b"))
    finally out.close()

  test("Filter.all contains exactly the named catalog — this assertion is the registry"):
    // `all` is a hand-maintained mirror of the companion's vals: a filter added without an entry here
    // fails silently everywhere `all` is used. Naming each one turns that omission into a test failure.
    assertEquals(
      Filter.all.map(_.name),
      Seq(
        "grayscale",
        "sepia",
        "invert",
        "warm",
        "cool",
        "vivid",
        "muted",
        "noir",
        "vintage",
        "cartoon",
        "sketch",
        "posterize",
        "emboss",
        "softBlur",
        "sharpen",
        "heatmap",
        "dramatic"
      )
    )

  test("a composed name keeps a pair in full, then collapses to first+…+last"):
    // Unbounded `a+b+c+…` grows with every composition; the cap keeps the label a label.
    assertEquals(Filter.grayscale.andThen(Filter.invert).name, "grayscale+invert")
    val four = Filter.grayscale.andThen(Filter.invert).andThen(Filter.warm).andThen(Filter.cool)
    assertEquals(four.name, "grayscale+…+cool")
