package scalacv.vision

import org.opencv.core.{CvType, Mat, Range, Scalar as CvScalar}

import scalacv.{Managed, OpenCv, Size}

/** [[TensorShape.validate]]: the shared caller-error gate every model decoder runs before reading floats. */
class TensorShapeTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private val ValidSize = Size(100, 80)

  // A NaN extent cannot reach validate: the Size constructor already rejects it.
  test("a zero or larger-than-Int image size is rejected, naming the size"):
    Managed.use(Mat(Array(1, 2, 3), CvType.CV_32F, CvScalar.all(0))): tensor =>
      for size <- Seq(Size(0, 80), Size(100, 0), Size(Int.MaxValue.toDouble * 2, 80)) do
        val e = intercept[IllegalArgumentException](TensorShape.validate(tensor, size))
        assert(e.getMessage.contains("image size"), e.getMessage)

  test("a non-contiguous tensor is rejected"):
    Managed.use(Mat(4, 6, CvType.CV_32F, CvScalar.all(0))): parent =>
      Managed.use(parent.colRange(Range(1, 3))): column =>
        assert(!column.isContinuous, "a column slice of a wider Mat is a strided view")
        val e = intercept[IllegalArgumentException](TensorShape.validate(column, ValidSize))
        assert(e.getMessage.contains("contiguous"), e.getMessage)

  test("a valid tensor returns its extents in axis order"):
    Managed.use(Mat(Array(1, 17, 4, 5), CvType.CV_32F, CvScalar.all(0))): tensor =>
      assertEquals(TensorShape.validate(tensor, ValidSize), Vector(1, 17, 4, 5))
