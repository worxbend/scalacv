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
