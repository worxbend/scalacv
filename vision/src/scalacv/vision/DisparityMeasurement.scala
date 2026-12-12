package scalacv.vision

import org.opencv.core.{CvType, Mat}

import scalacv.*

/** Owned stereo disparity in pixels, independent of display normalization. Close after use. Nonfinite and
  * nonpositive samples are invalid, not evidence of free space. Not thread-safe.
  */
final class DisparityMeasurement private (
    private val values: Managed[Mat],
    private val mask: Managed[Mat]
) extends AutoCloseable:
  /** Width in pixels.
    *
    * @throws java.lang.IllegalStateException
    *   after [[close]].
    */
  def width: Int = values.get.cols

  /** Height in pixels.
    *
    * @throws java.lang.IllegalStateException
    *   after [[close]].
    */
  def height: Int = values.get.rows

  /** A valid disparity in pixels, or None for an invalid correspondence.
    *
    * @throws IllegalArgumentException
    *   if `(x, y)` lies outside the map.
    * @throws java.lang.IllegalStateException
    *   after [[close]].
    */
  def at(x: Int, y: Int): Option[Double] =
    require(
      x >= 0 && x < width && y >= 0 && y < height,
      s"sample ($x, $y) outside the ${width}x$height disparity map"
    )
    Option.when(mask.get.get(y, x)(0) != 0)(values.get.get(y, x)(0))

  /** Caller-owned copy of the CV_32FC1 pixel disparities (invalid samples are zero). The copy is independent
    * and stays valid after this measurement is closed; release it separately.
    *
    * @throws java.lang.IllegalStateException
    *   after [[close]].
    * @throws CvError.NativeCall
    *   if OpenCV cannot copy the pixels.
    */
  def pixelsCopy: Managed[Mat] = Managed(Cv.orThrow("DisparityMeasurement.pixelsCopy")(values.get.clone()))

  /** Caller-owned copy of the CV_8UC1 validity mask: 255 valid, zero unknown. The copy is independent and
    * stays valid after this measurement is closed; release it separately.
    *
    * @throws java.lang.IllegalStateException
    *   after [[close]].
    * @throws CvError.NativeCall
    *   if OpenCV cannot copy the mask.
    */
  def validityCopy: Managed[Mat] = Managed(Cv.orThrow("DisparityMeasurement.validityCopy")(mask.get.clone()))

  /** The CV_32FC1 pixel disparities, borrowed: read-only and valid only until [[close]], which it rejects
    * afterwards like every other accessor.
    */
  private[vision] def borrowPixels: Mat = values.get

  /** The CV_8UC1 validity mask, borrowed under the same rules as [[borrowPixels]]. */
  private[vision] def borrowValidity: Mat = mask.get

  /** Display-only image using an explicit fixed pixel scale; invalid pixels are black. This is not metric
    * depth: depth additionally requires calibrated focal length and baseline.
    *
    * @throws IllegalArgumentException
    *   if `maxDisparityPixels` is not finite and positive.
    * @throws java.lang.IllegalStateException
    *   after [[close]].
    * @throws CvError.NativeCall
    *   if OpenCV cannot convert the pixels.
    */
  def visualize(maxDisparityPixels: Double): Image =
    val scale = 255.0 / maxDisparityPixels
    require(
      maxDisparityPixels.isFinite && maxDisparityPixels > 0 && scale.isFinite,
      s"display scale must be finite and positive, got $maxDisparityPixels"
    )
    Image.wrap(
      Mats.produce("DisparityMeasurement.visualize")(
        values.get.convertTo(_, CvType.CV_8U, scale)
      )
    )

  /** Releases both native buffers. Idempotent. */
  def close(): Unit =
    Cleanup.releasingAfter(mask.release())(values.release())

object DisparityMeasurement:
  /** Copies a borrowed CV_32FC1 pixel-disparity matrix, deriving an independent validity mask. Positive
    * finite values are valid. Zero, negative and nonfinite values are unknown.
    *
    * @throws IllegalArgumentException
    *   if `pixels` is not a nonempty 2-D CV_32FC1 matrix.
    * @throws CvError.NativeCall
    *   if OpenCV cannot copy `pixels` or allocate the validity mask.
    */
  def fromPixels(pixels: Mat): DisparityMeasurement =
    requirePixels(pixels)
    adoptPixels(Managed(Cv.orThrow("DisparityMeasurement.fromPixels")(pixels.clone())))

  /** [[fromPixels]] without the copy: takes ownership of `values` (a CV_32FC1 pixel-disparity matrix nobody
    * else holds), zeroes its unknown pixels in place and derives the mask. On failure `values` is released.
    *
    * @throws IllegalArgumentException
    *   if `values` is not a nonempty 2-D CV_32FC1 matrix.
    */
  private[vision] def adoptPixels(values: Managed[Mat]): DisparityMeasurement =
    Cleanup.releasingOnFailure(values.release()):
      val pixels = values.get
      requirePixels(pixels)
      val mask =
        Managed(
          Cv.orThrow("DisparityMeasurement.fromPixels")(Mat.zeros(pixels.rows, pixels.cols, CvType.CV_8UC1))
        )
      Cleanup.releasingOnFailure(mask.release()):
        val maskMat = mask.get
        val row = new Array[Float](pixels.cols)
        val valid = new Array[Byte](pixels.cols)
        Cv.orThrow("DisparityMeasurement.fromPixels"):
          for y <- 0 until pixels.rows do
            pixels.get(y, 0, row)
            for x <- row.indices do
              valid(x) = (if row(x).isFinite && row(x) > 0 then 255 else 0).toByte
              if valid(x) == 0 then row(x) = 0
            pixels.put(y, 0, row)
            maskMat.put(y, 0, valid)
        new DisparityMeasurement(values, mask)

  private def requirePixels(pixels: Mat): Unit =
    require(
      pixels.dims() == 2 && !pixels.empty() && pixels.`type`() == CvType.CV_32FC1,
      s"disparity must be nonempty 2-D CV_32FC1 in pixels, got ${pixels.dims()}-D " +
        s"${CvType.typeToString(pixels.`type`())}${if pixels.empty() then " (empty)" else ""}"
    )
