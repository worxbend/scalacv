package scalacv

import scala.util.Using

import org.opencv.core as cv
import org.opencv.core.{Core, CvType, Mat}
import org.opencv.imgproc.Imgproc

/** The `deskew` pipeline's edges: the `maxAngle` precondition, the blank page, and a skew the caller asked to
  * leave alone. The straightening itself is covered end to end in the vision module's OCR suite.
  */
class DeskewTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  /** A white page with one black bar tilted by `degrees` — enough ink for `minAreaRect` to read a skew. */
  private def tiltedBar(degrees: Double): Mat =
    val page = Mat(200, 200, CvType.CV_8UC1, cv.Scalar(255))
    Cleanup.releasingOnFailure(page.release()):
      val corners = new Array[cv.Point](4)
      cv.RotatedRect(cv.Point(100, 100), cv.Size(140, 30), degrees).points(corners)
      Using.resource(Managed(cv.MatOfPoint(corners*))): bar =>
        Imgproc.fillConvexPoly(page, bar.get, cv.Scalar(0))
      page

  private def identical(a: Mat, b: Mat): Boolean = Core.norm(a, b, Core.NORM_INF) == 0.0

  test("deskew rejects a maxAngle outside (0, 90], naming the value, and accepts 90"):
    Managed.use(tiltedBar(0)): page =>
      for maxAngle <- Seq(0.0, -1.0, 90.5) do
        val e = intercept[IllegalArgumentException](page.deskew(maxAngle))
        assert(e.getMessage.contains(maxAngle.toString), e.getMessage)
      page.deskew(90).release()

  test("a blank page comes back as an unaliased copy of itself"):
    Managed.use(Mat(50, 80, CvType.CV_8UC1, cv.Scalar(255))): blank =>
      Using.resource(blank.deskew()): out =>
        assertNotEquals(out.get.dataAddr(), blank.dataAddr(), "the result must not alias the receiver")
        assert(identical(out.get, blank), "a blank page has nothing to straighten")

  test("a skew beyond maxAngle is left alone, while within it the page is rotated"):
    Managed.use(tiltedBar(20)): page =>
      Using.resource(page.deskew(maxAngle = 10)): untouched =>
        assertNotEquals(untouched.get.dataAddr(), page.dataAddr(), "the result must not alias the receiver")
        assert(identical(untouched.get, page), "a 20 degree skew is beyond a 10 degree maxAngle")
      Using.resource(page.deskew(maxAngle = 45)): straightened =>
        assert(!identical(straightened.get, page), "a 20 degree skew is within 45 degrees, so it is rotated")

  test("deskew rejects a 2-channel Mat"):
    Managed.use(Mat(20, 20, CvType.CV_8UC2)): twoChannel =>
      val e = intercept[IllegalArgumentException](twoChannel.deskew())
      assert(e.getMessage.contains("2-channel"), e.getMessage)

  test("deskew produces identical results on 1-channel and 3-channel inputs and keeps inputs intact"):
    Managed.use(tiltedBar(15)): gray =>
      Managed.use(gray.clone()): graySnapshot =>
        Using.resource(gray.cvtColor(ColorConversion.GrayToBgr)): bgr =>
          Using.resource(gray.deskew()): grayOut =>
            Using.resource(bgr.get.deskew()): bgrOut =>
              assert(identical(gray, graySnapshot), "1-channel receiver must not be mutated")
              assertEquals(bgrOut.get.channels, 3)
              Using.resource(grayOut.get.cvtColor(ColorConversion.GrayToBgr)): expectedBgr =>
                assert(
                  identical(bgrOut.get, expectedBgr.get),
                  "3-channel deskew must match 1-channel deskew pixel-for-pixel"
                )
