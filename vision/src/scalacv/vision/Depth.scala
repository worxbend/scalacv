package scalacv.vision

import org.opencv.calib3d.StereoSGBM
import org.opencv.core.{Core, CvType, Mat}

import scalacv.*

/** One detected obstacle: where it is in the frame and how near it is (`0` far … `1` right in front). */
final case class Obstacle(region: Rect, nearness: Double)

/** Depth from a rectified stereo pair — the basis of obstacle detection on a robot or drone.
  *
  * A [[disparity]] map encodes how far each pixel shifts between the left and right cameras, which is inverse
  * to distance: nearer things shift more. [[Obstacles.fromDisparity]] then reads the near-field blobs off it.
  *
  * The pair must already be **rectified** (row-aligned) — that is a one-time camera-calibration step OpenCV
  * also provides (`stereoRectify`), done off the hot path, so it is not wrapped here.
  */
object StereoDepth:

  private given Releasable[StereoSGBM] = Releasable.nativeHandle

  /** The default disparity search range for [[disparity]] and [[measure]]: a positive multiple of 16. */
  private[vision] inline val DefaultNumDisparities = 64

  /** The default odd matching-window size for [[disparity]] and [[measure]]. */
  private[vision] inline val DefaultBlockSize = 9

  /** A disparity map from a rectified `left`/`right` pair, as an 8-bit single-channel [[Image]] normalised so
    * **brighter = nearer**. `numDisparities` (the depth range searched) must be positive and a multiple of
    * 16; `blockSize` is the odd matching window. Display only: per-frame normalization is NOT a stable
    * proximity scale. For measurement/navigation use [[measure]] instead.
    *
    * @throws IllegalArgumentException
    *   if `numDisparities` is not a positive multiple of 16, `blockSize` is not odd and at least 3, the two
    *   images differ in size, or either has 2 channels (neither grey nor convertible to grey).
    * @throws CvError.NativeCall
    *   if OpenCV cannot create the stereo matcher or the match itself fails.
    */
  def disparity(
      left: Image,
      right: Image,
      numDisparities: Int = DefaultNumDisparities,
      blockSize: Int = DefaultBlockSize
  ): Image =
    Producing[Image]: keep =>
      withRaw(left, right, numDisparities, blockSize)(raw => keep(Image.wrap(raw.normalize(0, 255))))

  /** Measures owned pixel disparity and validity. Inputs are borrowed and must already be rectified. Unlike
    * [[disparity]], values do not change when an unrelated scene extremum changes.
    *
    * @throws IllegalArgumentException
    *   if `numDisparities` is not a positive multiple of 16, `blockSize` is not odd and at least 3, the two
    *   images differ in size, or either has 2 channels (neither grey nor convertible to grey).
    * @throws CvError.NativeCall
    *   if OpenCV cannot create the stereo matcher or the match itself fails.
    */
  def measure(
      left: Image,
      right: Image,
      numDisparities: Int = DefaultNumDisparities,
      blockSize: Int = DefaultBlockSize
  ): DisparityMeasurement =
    Producing[DisparityMeasurement]: keep =>
      withRaw(left, right, numDisparities, blockSize): raw =>
        // Converted straight into the measurement's own storage: no defensive copy, since no one else
        // holds it.
        val pixels = Mats.produce("StereoDepth.measure")(raw.convertTo(_, CvType.CV_32F, 1.0 / 16))
        keep(DisparityMeasurement.adoptPixels(pixels))

  private def withRaw[A](left: Image, right: Image, numDisparities: Int, blockSize: Int)(
      decode: Mat => A
  ): A =
    require(
      numDisparities > 0 && numDisparities % 16 == 0,
      s"numDisparities must be a positive multiple of 16, got $numDisparities"
    )
    require(blockSize >= 3 && blockSize % 2 == 1, s"blockSize must be odd and ≥ 3, got $blockSize")
    require(
      left.width == right.width && left.height == right.height,
      s"the stereo pair must match in size, got ${left.width}x${left.height} and " +
        s"${right.width}x${right.height}"
    )
    Mats.withGrayscale(left.mat): l =>
      Mats.withGrayscale(right.mat): r =>
        // Thrown, not returned: this method's contract is Image-or-throw, like the `compute` below.
        internal.NativeFactory
          .managed(
            "StereoSGBM.create",
            "OpenCV returned no stereo matcher — this build may not include the stereo module"
          )(StereoSGBM.create(0, numDisparities, blockSize))
          .use: sgbm =>
            Managed.use(Mat()): raw => // CV_16S disparity, fixed-point
              Cv.orThrow("StereoSGBM.compute")(sgbm.compute(l, r, raw))
              decode(raw)

/** Obstacle detection from a depth/disparity map. */
object Obstacles:

  /** Radius, in pixels, of the morphological closing that fills small gaps inside a near region. */
  private val GapCloseRadius = 2

  /** The near-field obstacles in a `disparity` map: connected regions closer than `minNearness`, each with
    * its mean nearness. Nearest first (highest mean nearness).
    *
    * The map must be 8-bit single-channel with brighter = nearer, as produced by [[StereoDepth.disparity]] or
    * [[DisparityMeasurement.visualize]]. It is borrowed, not consumed.
    *
    * @param minNearness
    *   how near (`0`…`1`) a region must be to count as an obstacle.
    * @param minArea
    *   ignore blobs smaller than this many pixels.
    * @throws IllegalArgumentException
    *   if `disparity` is not `CV_8UC1`, `minNearness` is outside `[0, 1]`, or `minArea` is negative.
    * @throws CvError.NativeCall
    *   if a native thresholding, morphology or contour step fails.
    */
  def fromDisparity(disparity: Image, minNearness: Double = 0.5, minArea: Int = 200): Seq[Obstacle] =
    require(
      disparity.mat.`type`() == CvType.CV_8UC1,
      s"the disparity map must be CV_8UC1, got ${CvType.typeToString(disparity.mat.`type`())}"
    )
    require(minNearness >= 0 && minNearness <= 1, s"minNearness must be in [0, 1], got $minNearness")
    ChangeMask.requireMinArea(minArea)
    val cutoff = (minNearness * 255).toInt.toDouble
    disparity.mat
      .threshold(cutoff, 255)
      .image
      .use: near =>
        near
          .morphology(MorphOp.Close, radius = GapCloseRadius)
          .use: cleaned =>
            Mats
              .blobs(cleaned, minArea)
              .map(region => Obstacle(region, meanNearness(disparity.mat, cleaned, region)))
              .sortBy(-_.nearness)

  /** Mean nearness over the `region` pixels that `mask` marks, so the background inside a blob's bounding box
    * (a thin diagonal obstacle, say) does not dilute it.
    */
  private def meanNearness(disparity: Mat, mask: Mat, region: Rect): Double =
    Cv.orThrow("Obstacles.fromDisparity"):
      val roi = region.toCv
      Managed.use(disparity.submat(roi)): patch =>
        Managed.use(mask.submat(roi))(regionMask => Core.mean(patch, regionMask).`val`(0) / 255.0)
