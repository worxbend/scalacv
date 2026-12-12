package scalacv

import java.security.MessageDigest

import scala.util.Using

import org.opencv.core as cv
import org.opencv.core.{Core, CvType, Mat}

import scalacv.Rejects.rejects
import scalacv.vision.*

/** Video-conferencing background effects and the segmentation-mask decode. Verified by construction — a
  * half-and-half mask must keep the person half and change only the background half.
  */
class BackgroundEffectTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private val W = 100
  private val H = 80

  /** An all-red BGR scene (the "person"/foreground content). */
  private def scene(): Image = Image.blank(W, H, Scalar(0, 0, 255))

  /** A mask with the left half white (person) and the right half black (background). */
  private def leftMask(): Image =
    Image
      .blank(W, H, Scalar.Black, channels = 1)
      .drawRect(Rect(0, 0, W / 2, H), Scalar.White, Thickness.Filled)

  test("replaceBackground keeps the person half and swaps the background half"):
    Using.Manager { use =>
      val img = use(scene())
      val mask = use(leftMask())
      val bg = use(Image.blank(W, H, Scalar(0, 255, 0))) // green
      val out = use(img.replaceBackground(mask, bg, feather = 0)) // hard edge for an exact pixel check
      assertEquals((out.width, out.height, out.channels), (W, H, 3))
      val left = out.mat.get(H / 2, 20) // person side → red
      val right = out.mat.get(H / 2, W - 20) // background side → green
      assert(left(2) > 200 && left(1) < 60, s"person half should stay red, got ${left.toList}")
      assert(right(1) > 200 && right(2) < 60, s"background half should be green, got ${right.toList}")
    }.get

  test("blurBackground preserves the image shape"):
    Using.Manager { use =>
      val img = use(scene())
      val mask = use(leftMask())
      val out = use(img.blurBackground(mask, strength = 5, feather = 3))
      assertEquals((out.width, out.height, out.channels), (W, H, 3))
    }.get

  test("blurBackground closes the receiver even when compositing throws (no leak on the error path)"):
    // A wrong-size mask trips alphaBlend's require. The compositing runs inside blurBackground's try,
    // so the receiver is consumed on the throw path too — before the fix it leaked, staying alive.
    Using
      .Manager: use =>
        // Closing a spent receiver is idempotent; it frees the image if the fix regressed and it is alive.
        val img = use(scene())
        val badMask = use(Image.blank(2, 2, Scalar.Black, channels = 1))
        intercept[IllegalArgumentException](img.blurBackground(badMask).close())
        // The receiver was spent, so touching it now must fail rather than read a leaked Mat.
        intercept[IllegalStateException](img.width): Unit
      .get

  test("replaceBackground closes the receiver even when compositing throws"):
    Using
      .Manager: use =>
        val img = use(scene())
        val badMask = use(Image.blank(2, 2, Scalar.Black, channels = 1))
        val bg = use(Image.blank(W, H, Scalar(0, 255, 0)))
        intercept[IllegalArgumentException](img.replaceBackground(badMask, bg).close())
        intercept[IllegalStateException](img.width): Unit
      .get

  test("a 3-channel mask is rejected as not CV_8UC1, spending the receiver either way"):
    // The alphaBlend scaladoc mandates CV_8UC1; a colour mask used to sail past the size check and die
    // later inside native code. Both verbs share the compositor, so check one of each shape.
    Using
      .Manager: use =>
        val colourMask = use(Image.blank(W, H, Scalar.White)) // 3 channels, right size
        val img = use(scene())
        intercept[IllegalArgumentException](img.blurBackground(colourMask).close())
        intercept[IllegalStateException](img.width): Unit
      .get
    Using
      .Manager: use =>
        val colourMask = use(Image.blank(W, H, Scalar.White))
        val img = use(scene())
        val bg = use(Image.blank(W, H, Scalar(0, 255, 0)))
        intercept[IllegalArgumentException](img.replaceBackground(colourMask, bg).close())
        intercept[IllegalStateException](img.width): Unit
      .get

  test("Segmenter.decodeMask thresholds a probability plane into a scaled person mask"):
    val h = 8
    val w = 10
    Using.Manager { use =>
      val tensor = use(Managed(Mat(Array(1, 1, h, w), CvType.CV_32F, cv.Scalar.all(0)))).get
      val flat = use(Managed(tensor.reshape(1, 1))).get // 1 row x (h*w), shares data
      val plane = Array.ofDim[Float](h * w)
      for y <- 0 until h; x <- 0 until w do plane(y * w + x) = if x < w / 2 then 0.9f else 0.1f
      flat.put(0, 0, plane)
      val mask = use(Segmenter.decodeMask(tensor, Size(W.toDouble, H.toDouble), threshold = 0.5f))
      assertEquals((mask.width, mask.height, mask.channels), (W, H, 1))
      assert(mask.mat.get(H / 2, 20)(0) > 200, "left (p=0.9) should be foreground/white")
      assertEquals(mask.mat.get(H / 2, W - 20)(0), 0.0, "right (p=0.1) should be background/black")
    }.get

  test(
    "segment runs blob → forward → decodeMask and takes the person mask from the last plane, borrowing the image"
  ):
    // Relu is the identity on a [0, 1] blob, so the mask is predictable from what was drawn: with the
    // default swapRB the blob's planes are (R, G, B), decodeMask takes the LAST of c = 3, and B/255 is 1.0
    // on the painted left half and 0.0 on the right — straddling the 0.5 threshold.
    TempDirs.withTempFile("scalacv-seg-", ".onnx", TinyOnnx.relu(Seq(1, 3, 4, 6))): f =>
      val net = Dnn.fromOnnx(f.toString).fold(e => fail(s"load failed: $e"), identity)
      try
        val img =
          Image.blank(W, H, Scalar.Black).drawRect(Rect(0, 0, W / 2, H), Scalar(255, 0, 0), Thickness.Filled)
        try
          val mask = img.segment(net.get, Size(6, 4))
          try
            assertEquals((mask.width, mask.height, mask.channels), (W, H, 1))
            assertEquals(mask.mat.get(H / 2, 20)(0), 255.0, "the blue half is the person")
            assertEquals(mask.mat.get(H / 2, W - 20)(0), 0.0, "the black half is background")
            assertEquals(img.width, W, "segment only reads the image, so it must still be alive")
          finally mask.close()
        finally img.close()
      finally net.release()

  test("decodeMask on a background/foreground 2-plane tensor thresholds the last plane, not the first"):
    val h = 8
    val w = 10
    Using.Manager { use =>
      val tensor = use(Managed(Mat(Array(1, 2, h, w), CvType.CV_32F, cv.Scalar.all(0)))).get
      val flat = use(Managed(tensor.reshape(1, 2))).get // 2 rows x (h*w), shares data
      // Plane 0 (background) is "person" everywhere; only plane 1 carries the left/right split. If the
      // decode read plane 0 the whole mask would be white.
      val background = Array.fill(h * w)(0.9f)
      val foreground = Array.ofDim[Float](h * w)
      for y <- 0 until h; x <- 0 until w do foreground(y * w + x) = if x < w / 2 then 0.9f else 0.1f
      flat.put(0, 0, background)
      flat.put(1, 0, foreground)
      val mask = use(Segmenter.decodeMask(tensor, Size(W.toDouble, H.toDouble), threshold = 0.5f))
      assertEquals(mask.mat.get(H / 2, 20)(0), 255.0, "left of the foreground plane is the person")
      assertEquals(mask.mat.get(H / 2, W - 20)(0), 0.0, "right of the foreground plane is background")
      val white = Core.countNonZero(mask.mat)
      assert(math.abs(white - W * H / 2) <= W * H / 20, s"expected about half the mask white, got $white")
    }.get

  test("decodeMask accepts a [C,H,W] tensor and counts a probability equal to the threshold as person"):
    val h = 8
    val w = 10
    Using.Manager { use =>
      val tensor = use(Managed(Mat(Array(1, h, w), CvType.CV_32F, cv.Scalar.all(0)))).get
      val flat = use(Managed(tensor.reshape(1, 1))).get
      val plane = Array.ofDim[Float](h * w)
      for y <- 0 until h; x <- 0 until w do plane(y * w + x) = if x < w / 2 then 0.5f else 0.49f
      flat.put(0, 0, plane)
      val mask = use(Segmenter.decodeMask(tensor, Size(w.toDouble, h.toDouble), threshold = 0.5f))
      assertEquals((mask.width, mask.height), (w, h))
      assertEquals(mask.mat.get(h / 2, 2)(0), 255.0, "p == threshold counts as person")
      assertEquals(mask.mat.get(h / 2, w - 3)(0), 0.0, "p just under the threshold is background")
    }.get

  test("decodeMask rejects a plain 2-D Mat as not a segmentation tensor"):
    Managed.use(Mat(8, 10, CvType.CV_32F, cv.Scalar.all(0.9))): twoD =>
      intercept[IllegalArgumentException](Segmenter.decodeMask(twoD, Size(10, 8)).close()): Unit

  test("blurBackground with a hard mask leaves the person half bit-identical and blurs only the background"):
    // A black square on each side gives the blur an edge to smear on both halves: on a flat person half a
    // blur-everything implementation would leave red as red and pass, so the person half has an edge too.
    Using.Manager { use =>
      val src = use(
        scene()
          .drawRect(Rect(20, 30, 10, 10), Scalar.Black, Thickness.Filled)
          .drawRect(Rect(70, 30, 10, 10), Scalar.Black, Thickness.Filled)
      )
      val ref = use(src.copy)
      val mask = use(leftMask())
      val out = use(src.blurBackground(mask, strength = 5, feather = 0))
      // alpha is exactly 1.0 over the person, so fg*1 + bg*0 converted back to 8-bit is exact.
      Managed.use(out.mat.submat(0, H, 0, W / 2)): left =>
        Managed.use(ref.mat.submat(0, H, 0, W / 2)): refLeft =>
          assertEquals(Core.norm(left, refLeft, Core.NORM_INF), 0.0, "the person half must be untouched")
      Managed.use(out.mat.submat(0, H, W / 2, W)): right =>
        Managed.use(ref.mat.submat(0, H, W / 2, W)): refRight =>
          assert(Core.norm(right, refRight, Core.NORM_INF) > 0, "the background half must change")
      val edge = out.mat.get(35, 70)(2) // midway down the square's left edge, red smeared into black
      assert(edge > 0 && edge < 255, s"a blurred edge is neither pure red nor pure black, got $edge")
    }.get

  test("blurBackground rejects a strength below 1 and a negative feather, spending the receiver either way"):
    val mask = leftMask()
    try
      val zeroStrength = scene()
      intercept[IllegalArgumentException](zeroStrength.blurBackground(mask, strength = 0).close())
      intercept[IllegalStateException](zeroStrength.width)
      val negativeFeather = scene()
      intercept[IllegalArgumentException](negativeFeather.blurBackground(mask, feather = -1).close())
      intercept[IllegalStateException](negativeFeather.width): Unit
    finally mask.close()

  test(
    "oversized feather names blurBackground or replaceBackground instead of alphaBlend, consuming the receiver"
  ):
    Using.Manager { use =>
      val mask = use(leftMask())
      val bg = use(Image.blank(W, H, Scalar(0, 255, 0)))

      val blurred = scene()
      rejects("blurBackground feather")(blurred.blurBackground(mask, feather = Int.MaxValue))
      intercept[IllegalStateException](blurred.width)

      val replaced = scene()
      rejects("replaceBackground feather")(replaced.replaceBackground(mask, bg, feather = Int.MaxValue))
      intercept[IllegalStateException](replaced.width): Unit
    }.get

  test("replaceBackground stretches a background of another size to the frame, borrowing the background"):
    Using.Manager { use =>
      val img = use(scene())
      val mask = use(leftMask())
      val bg = use(Image.blank(10, 8, Scalar(0, 255, 0))) // a tenth of the frame, flat green: exact resize
      val out = use(img.replaceBackground(mask, bg, feather = 0))
      assertEquals((out.width, out.height, out.channels), (W, H, 3))
      val left = out.mat.get(H / 2, 20)
      val right = out.mat.get(H / 2, W - 20)
      assert(left(2) > 200, s"person half should stay red, got ${left.toList}")
      assert(right(1) > 200 && right(2) < 60, s"background half should be green, got ${right.toList}")
      assertEquals((bg.width, bg.height), (10, 8), "the background is resized into a copy, not in place")
    }.get

  test("a BGRA image handed to blurBackground is rejected as not CV_8UC3 and is consumed"):
    // It used to reach OpenCV's 4-channel by 3-channel multiply and fail there as a NativeCall.
    Using.Manager { use =>
      val img = use(Image.blank(W, H, Scalar(0, 0, 255, 255), channels = 4))
      val mask = use(leftMask())
      rejects("the image must be CV_8UC3, got CV_8UC4")(img.blurBackground(mask))
      intercept[IllegalStateException](img.width): Unit
    }.get

  test("a 16-bit image is rejected as not CV_8UC3 instead of being saturated to 8 bits, and is consumed"):
    Using.Manager { use =>
      val img = use(Image.wrap(Managed(Mat(H, W, CvType.CV_16UC3, cv.Scalar.all(1000)))))
      val mask = use(leftMask())
      rejects("the image must be CV_8UC3, got CV_16UC3")(img.blurBackground(mask))
      intercept[IllegalStateException](img.width): Unit
    }.get

  test("a grey background is rejected as not CV_8UC3, borrowing the background and consuming the image"):
    Using.Manager { use =>
      val img = use(scene())
      val mask = use(leftMask())
      val greyBg = use(Image.blank(W, H, Scalar.Black, channels = 1))
      rejects("the background must be CV_8UC3, got CV_8UC1")(img.replaceBackground(mask, greyBg))
      intercept[IllegalStateException](img.width)
      assertEquals(greyBg.channels, 1, "the background is borrowed, so it is still alive")
    }.get

  /** A deterministic textured BGR frame, so every blend weight meets a distinct pixel value. */
  private def texturedScene(seed: Int): Image =
    val bytes = Array.tabulate(W * H * 3)(i => ((i * 37 + seed) ^ (i / 3 * 11)).toByte)
    Image.blank(W, H).paint(_.put(0, 0, bytes): Unit)

  /** A horizontal-ramp mask, so the hard (feather 0) blend also sees fractional alphas. */
  private def rampMask(): Image =
    val ramp = Array.tabulate(W * H)(i => (i % W * 255 / (W - 1)).toByte)
    Image.blank(W, H, Scalar.Black, channels = 1).paint(_.put(0, 0, ramp): Unit)

  private def pixelSha256(img: Image): String =
    val bytes = new Array[Byte](img.width * img.height * img.channels)
    img.mat.get(0, 0, bytes): Unit
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"$b%02x").mkString

  test("blurBackground and replaceBackground output is pinned bit for bit, hard and feathered"):
    // Characterization: pins alphaBlend's float arithmetic, so a reorganised blend cannot drift by a bit.
    Using.Manager { use =>
      val mask = use(rampMask())
      val bg = use(texturedScene(seed = 5))
      val hashes =
        for feather <- Seq(0, 3)
        yield Using.Manager { useOutput =>
          val blurred =
            useOutput(texturedScene(seed = 1).blurBackground(mask, strength = 4, feather = feather))
          val replaced = useOutput(texturedScene(seed = 2).replaceBackground(mask, bg, feather = feather))
          (pixelSha256(blurred), pixelSha256(replaced))
        }.get
      assertEquals(
        hashes,
        Seq(
          (
            "d16e86c32ed2527e7278c46e94d35eaf6abe28cd7a7ca64a9905d59323c6b366",
            "822daeca4e9c0612616c232a41f5131f8d47c6a48d12674066d2cb599cac7e55"
          ),
          (
            "e5e79ff94c14d1a59f218e4cb5777957d7363169787970db7cd27219490f1130",
            "3e8e0f0ebcfbcfcd374f4a70248a3c781f7ce91e8a56f0293c954a5b74c44fa7"
          )
        )
      )
    }.get
