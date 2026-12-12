package scalacv.vision

import org.opencv.core.{CvType, Mat}

import scalacv.{Preconditions, Size}

/** Validation before float-array reads or reshapes; axes are model-specific, storage is shared. */
private[vision] object TensorShape:
  def validate(output: Mat, imageSize: Size): Vector[Int] =
    Preconditions.requirePositiveRasterSize("TensorShape.validate", imageSize, "image size")
    require(
      !output.empty() && output.depth() == CvType.CV_32F && output.channels() == 1,
      s"tensor must be nonempty single-channel CV_32F, got ${CvType.typeToString(output.`type`())}" +
        (if output.empty() then " (empty)" else "")
    )
    require(output.isContinuous(), "tensor must be contiguous")
    val shape = Vector.tabulate(output.dims())(output.size)
    require(
      shape.forall(_ > 0) && output.total() <= Int.MaxValue,
      s"tensor extents must be positive and addressable, got ${shape.mkString("[", ",", "]")}"
    )
    shape
