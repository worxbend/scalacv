package scalacv.vision

import org.opencv.core.{CvType, Mat}

import scalacv.*

/** `FaceDetect.decodeFaces` on synthetic result Mats, so the malformed-row contract is pinned without the
  * YuNet model or the network.
  */
class FaceDetectDecodeTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private def decodeRow(row: Array[Float]): Seq[Face] =
    Managed.use(Mat(1, FaceDetect.ResultColumns, CvType.CV_32F)): faces =>
      faces.put(0, 0, row): Unit
      FaceDetect.decodeFaces(faces)

  private def wellFormedRow: Array[Float] =
    FaceDetect.toRow(Face(Rect(1, 2, 30, 40), Seq.fill(FaceDetect.LandmarkCount)(Point(5, 6)), 0.9f))

  test("a well-formed row decodes to the face it encodes"):
    assertEquals(decodeRow(wellFormedRow).map(_.box), Seq(Rect(1, 2, 30, 40)))

  test("a row with a negative box width is a NativeCall, not Rect's IllegalArgumentException"):
    val row = wellFormedRow
    row(2) = -5f
    intercept[CvError.NativeCall](decodeRow(row))

  test("a row with a non-finite box origin or extent is a NativeCall"):
    for column <- 0 until 4; bad <- Seq(Float.NaN, Float.PositiveInfinity) do
      val row = wellFormedRow
      row(column) = bad
      intercept[CvError.NativeCall](decodeRow(row))
