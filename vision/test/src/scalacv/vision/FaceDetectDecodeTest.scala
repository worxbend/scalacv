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
    for column <- 0 until 4; bad <- Seq(Float.NaN, Float.PositiveInfinity, Float.NegativeInfinity) do
      val row = wellFormedRow
      row(column) = bad
      intercept[CvError.NativeCall](decodeRow(row))

  test("a row with a non-finite landmark or score is a NativeCall"):
    for column <- 4 until FaceDetect.ResultColumns; bad <- Seq(Float.NaN, Float.PositiveInfinity) do
      val row = wellFormedRow
      row(column) = bad
      intercept[CvError.NativeCall](decodeRow(row))

  test("a row whose box coordinate or extent overflows Int on rounding is a NativeCall"):
    val overflowOrigin = Seq(1e20f, -1e20f, 2147483648.0f, Math.nextDown(-2147483648.0f))
    for column <- 0 until 2; bad <- overflowOrigin do
      val row = wellFormedRow
      row(column) = bad
      intercept[CvError.NativeCall](decodeRow(row))
    for column <- 2 until 4; bad <- Seq(1e20f, 2147483648.0f) do
      val row = wellFormedRow
      row(column) = bad
      intercept[CvError.NativeCall](decodeRow(row))

  test("a row with boundary Int-representable box coordinates decodes without saturating"):
    val row = wellFormedRow
    val maxFloatInInt = Math.nextDown(2147483648.0f)
    row(0) = Int.MinValue.toFloat
    row(1) = maxFloatInInt
    row(2) = 0f
    row(3) = 10f
    assertEquals(decodeRow(row).map(_.box), Seq(Rect(Int.MinValue, maxFloatInInt.round, 0, 10)))
