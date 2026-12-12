package scalacv

import java.awt.image.{BufferedImage, DataBufferByte}

import scala.util.Using

import org.opencv.core.{Core, CvType, Mat, Scalar as CvScalar}

import scalacv.Rejects.rejects

/** BufferedImage interop. The Models downloader, which used to share this suite, has its own [[ModelsTest]].
  */
class InteropTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  test("a 3-channel image round-trips through BufferedImage preserving pixels"):
    val img = Image.blank(20, 12, Scalar(30, 60, 200)) // BGR
    try
      val bi = img.toBufferedImage
      assertEquals((bi.getWidth, bi.getHeight), (20, 12))
      assertEquals(bi.getType, BufferedImage.TYPE_3BYTE_BGR)
      val back = Image.fromBufferedImage(bi)
      try
        val p = back.mat.get(6, 10)
        assert(
          math.abs(p(0) - 30) < 2 && math.abs(p(1) - 60) < 2 && math.abs(p(2) - 200) < 2,
          s"pixel should survive the round trip, got ${p.toList}"
        )
      finally back.close()
    finally img.close()

  test("a grey image converts to a TYPE_BYTE_GRAY BufferedImage"):
    val img = Image.blank(8, 8, Scalar(128), channels = 1)
    try
      val bi = img.toBufferedImage
      assertEquals(bi.getType, BufferedImage.TYPE_BYTE_GRAY)
      assertEquals((bi.getWidth, bi.getHeight), (8, 8))
    finally img.close()

  test("a non-continuous submat converts with the right pixels (clone-to-continue path)"):
    // A cropped region of a larger Mat is a non-continuous view: its rows carry the parent's stride.
    // toBufferedImage must still emit exactly the submat's pixels, not read across the padding.
    val parent = Image.blank(40, 40, Scalar(10, 20, 30))
    try
      val view = parent.mat.submat(org.opencv.core.Rect(8, 8, 16, 12))
      try
        assert(!view.isContinuous, "the fixture must be non-continuous for this to exercise the branch")
        val bi = Interop.toBufferedImage(view)
        assertEquals((bi.getWidth, bi.getHeight), (16, 12))
        val back = Image.fromBufferedImage(bi)
        try
          val p = back.mat.get(6, 10)
          assert(
            math.abs(p(0) - 10) < 2 && math.abs(p(1) - 20) < 2 && math.abs(p(2) - 30) < 2,
            s"submat pixel should survive the conversion, got ${p.toList}"
          )
        finally back.close()
      finally view.release()
    finally parent.close()

  test("a 4-channel image flattens to a 3-byte BGR BufferedImage"):
    val img = Image.blank(10, 8, Scalar(30, 60, 200, 255), channels = 4)
    try
      val bi = img.toBufferedImage
      assertEquals(bi.getType, BufferedImage.TYPE_3BYTE_BGR)
      assertEquals((bi.getWidth, bi.getHeight), (10, 8))
      val back = Image.fromBufferedImage(bi)
      try
        val p = back.mat.get(4, 5)
        assert(
          math.abs(p(0) - 30) < 2 && math.abs(p(1) - 60) < 2 && math.abs(p(2) - 200) < 2,
          s"BGRA pixel should flatten to BGR, got ${p.toList}"
        )
      finally back.close()
    finally img.close()

  test("fromBufferedImage accepts an ARGB source and yields a 3-channel image"):
    val argb = BufferedImage(6, 6, BufferedImage.TYPE_INT_ARGB)
    argb.setRGB(3, 3, 0xff00ff00) // opaque green
    val img = Image.fromBufferedImage(argb)
    try
      assertEquals(img.channels, 3)
      val p = img.mat.get(3, 3) // BGR: green is (0, 255, 0)
      assert(p(1) > 200 && p(0) < 60 && p(2) < 60, s"expected green, got ${p.toList}")
    finally img.close()

  test(
    "toBufferedImage rejects a non-8-bit, an empty, and a 2-channel Mat before any raster is touched, and a 1×1 image round-trips"
  ):
    Managed.use(Mat(4, 4, CvType.CV_16UC1)) { m =>
      val e = intercept[IllegalArgumentException](Interop.toBufferedImage(m))
      assert(e.getMessage.contains("8-bit"), e.getMessage)
      assert(e.getMessage.contains("normalize"), s"the remedy should be named, got: ${e.getMessage}")
    }
    Managed.use(Mat(4, 4, CvType.CV_32FC3)) { m =>
      val e = intercept[IllegalArgumentException](Interop.toBufferedImage(m))
      assert(e.getMessage.contains("8-bit"), e.getMessage)
    }
    // An empty Mat reports depth CV_8U, so it clears the depth guard and must be caught by the next one.
    Managed.use(Mat()) { m =>
      val e = intercept[IllegalArgumentException](Interop.toBufferedImage(m))
      assert(e.getMessage.contains("non-empty"), e.getMessage)
    }
    Managed.use(Mat(4, 4, CvType.CV_8UC2)) { m =>
      val e = intercept[IllegalArgumentException](Interop.toBufferedImage(m))
      assert(e.getMessage.contains("channel count: 2"), e.getMessage)
    }
    Managed.use(Mat(Array(2, 4, 4), CvType.CV_8UC3, CvScalar.all(0))) { m =>
      rejects("2-D image, got 3 dims")(Interop.toBufferedImage(m))
    }
    val img = Image.blank(1, 1, Scalar(1, 2, 3))
    try
      val bi = img.toBufferedImage
      assertEquals((bi.getWidth, bi.getHeight), (1, 1))
      val back = Image.fromBufferedImage(bi)
      try assertEquals(back.mat.get(0, 0).toSeq, Seq(1.0, 2.0, 3.0))
      finally back.close()
    finally img.close()

  test(
    "fromBufferedImage of a 3BYTE_BGR sub-image takes the safe path and yields the sub-region's own pixels; a BYTE_GRAY source yields three equal channels"
  ):
    val parent = BufferedImage(20, 16, BufferedImage.TYPE_3BYTE_BGR)
    for x <- 0 until 20; y <- 0 until 16 do parent.setRGB(x, y, (x * 10 << 16) | (y * 10 << 8) | 7)
    val sub = parent.getSubimage(5, 4, 8, 6)
    // A sub-image shares its parent's backing array, so the exact-length guard is what keeps the fast path
    // from copying the parent's rows into the child's Mat.
    assertNotEquals(sub.getRaster.getDataBuffer.getSize, 8 * 6 * 3)
    val img = Image.fromBufferedImage(sub)
    try
      assertEquals((img.width, img.height), (8, 6))
      assertEquals(img.mat.get(0, 0).toSeq, Seq(7.0, 40.0, 50.0)) // parent (5, 4): B=7, G=4·10, R=5·10
      assertEquals(img.mat.get(5, 7).toSeq, Seq(7.0, 90.0, 120.0)) // parent (12, 9)
    finally img.close()

    val grey = BufferedImage(6, 6, BufferedImage.TYPE_BYTE_GRAY)
    grey.getRaster.setSample(2, 3, 0, 90)
    val g = Image.fromBufferedImage(grey)
    try
      assertEquals(g.channels, 3)
      // Java2D's ByteGray→ThreeByteBgr blit replicates the sample into each channel, so this is exact.
      assertEquals(g.mat.get(3, 2).toSeq, Seq(90.0, 90.0, 90.0))
      assertEquals(g.mat.get(0, 0).toSeq, Seq(0.0, 0.0, 0.0))
    finally g.close()

  test("a 3-, 1- and 4-channel image round-trips through BufferedImage bit-for-bit"):
    // Non-uniform fixtures: a flat fill would let a stride or row-order bug hide behind identical pixels.
    // These paths are pure byte copies with no codec involved, so exact equality is honest here.
    Using.resource(
      Image.blank(20, 12, Scalar(30, 60, 200)).drawRect(Rect(3, 2, 6, 5), Scalar.Red, Thickness.Filled)
    ) { bgr =>
      Using.resource(Image.fromBufferedImage(bgr.toBufferedImage)) { back =>
        assertEquals(Core.norm(bgr.mat, back.mat, Core.NORM_INF), 0.0)
      }
    }

    Using.resource(
      Image.blank(8, 8, Scalar(128), channels = 1).drawRect(Rect(1, 1, 3, 3), Scalar(7), Thickness.Filled)
    ) { grey =>
      // fromBufferedImage always yields 3 channels, so the comparison baseline is the grey image widened to BGR.
      Using.resources(
        Image.fromBufferedImage(grey.toBufferedImage),
        grey.copy.convert(ColorConversion.GrayToBgr)
      ) { (back, expected) =>
        assertEquals(Core.norm(expected.mat, back.mat, Core.NORM_INF), 0.0)
      }
    }

    Using.resource(
      Image
        .blank(10, 8, Scalar(30, 60, 200, 255), channels = 4)
        .drawRect(Rect(2, 2, 4, 3), Scalar(9, 8, 7, 255), Thickness.Filled)
    ) { bgra =>
      Using.resources(
        Image.fromBufferedImage(bgra.toBufferedImage),
        bgra.copy.convert(ColorConversion.BgraToBgr)
      ) { (back, expected) =>
        assertEquals(Core.norm(expected.mat, back.mat, Core.NORM_INF), 0.0)
      }
    }

  test("toBufferedImage rejects oversized 2-D Mats before AWT int-size overflow"):
    def assertOverflowRejected(cvType: Int, targetCols: Int, targetRows: Int): Unit =
      val oversized = new Mat(4, 4, cvType):
        override def cols(): Int = targetCols
        override def rows(): Int = targetRows
      Managed.use(oversized): mat =>
        val e = intercept[IllegalArgumentException](Interop.toBufferedImage(mat))
        assert(e.getMessage.contains("Int.MaxValue"), e.getMessage)

    // 40000 * 40000 * 3 = 4_800_000_000L, which wraps positive in 32-bit int without the Long check.
    assertOverflowRejected(CvType.CV_8UC3, 40000, 40000)
    assertOverflowRejected(CvType.CV_8UC4, 30000, 30000)
    assertOverflowRejected(CvType.CV_8UC1, 50000, 50000)

  test("fromBufferedImage falls back to Graphics2D when a TYPE_3BYTE_BGR image does not use DataBufferByte"):
    val backing = BufferedImage(6, 5, BufferedImage.TYPE_INT_RGB)
    backing.setRGB(4, 3, 0x00112233) // R=0x11, G=0x22, B=0x33
    val customBgr = new BufferedImage(
      backing.getColorModel,
      backing.getRaster,
      backing.isAlphaPremultiplied,
      null
    ):
      override def getType: Int = BufferedImage.TYPE_3BYTE_BGR
    assertEquals(customBgr.getType, BufferedImage.TYPE_3BYTE_BGR)
    assert(!customBgr.getRaster.getDataBuffer.isInstanceOf[DataBufferByte])
    Using.resource(Image.fromBufferedImage(customBgr)): img =>
      assertEquals((img.width, img.height, img.channels), (6, 5, 3))
      assertEquals(img.mat.`type`(), CvType.CV_8UC3)

  test("toBufferedImage borrows the source Image without consuming or modifying it"):
    for (channels, scalar) <- Seq((1, Scalar(128)), (3, Scalar(10, 20, 30)), (4, Scalar(10, 20, 30, 255))) do
      Using.resource(Image.blank(8, 6, scalar, channels)): img =>
        val addrBefore = img.mat.dataAddr()
        val bi = img.toBufferedImage
        assertEquals((bi.getWidth, bi.getHeight), (8, 6))
        assertEquals((img.width, img.height, img.channels), (8, 6, channels))
        assertEquals(img.mat.dataAddr(), addrBefore)
