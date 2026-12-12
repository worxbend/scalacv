package scalacv.vision

import org.opencv.core.{Core, CvType, Mat, Point as CvPoint, Scalar as CvScalar, Size as CvSize}
import org.opencv.imgproc.Imgproc

import scalacv.*

/** A suggested steering action from what is ahead. */
enum Steering:
  case Straight, Left, Right, Stop

/** The navigator's read of the scene: the chosen [[Steering]], how clear the path ahead is (`0` blocked … `1`
  * wide open), and the raw near-ness of each third.
  */
final case class Guidance(
    steering: Steering,
    clearanceAhead: Double,
    leftNearness: Double,
    centreNearness: Double,
    rightNearness: Double
):

  /** The centre third's near-ness — the preferred spelling of [[centreNearness]], which is kept as the field
    * (and pattern-match position) for compatibility.
    */
  def centerNearness: Double = centreNearness

/** Reactive obstacle avoidance — turning a depth reading into a steering suggestion.
  *
  * The simplest useful navigation primitive: split the view ahead into left / centre / right, measure how
  * near the closest thing is in each (from a [[StereoDepth]] disparity map, brighter = nearer), and steer
  * toward the clearest when something looms in the centre. It is memoryless and reflexive — a
  * Braitenberg-style avoider, not a planner; a planner layers a map and a goal on top (see the navigation
  * guide).
  */
object Navigator:

  /** Side of the square local-mean window, in pixels; smaller only when a band is narrower than this. */
  private val LocalWindow = 5

  /** Rounding slack below `1.0` within which a normalised nearness counts as fully saturated. */
  private val SaturationEpsilon = 1e-12

  /** Heuristic steering from measured disparity with explicit pixel thresholds. Invalid correspondence pixels
    * are conservatively treated as blocked. Guidance nearness is relative to `blockedPixels`. Uses a maximum
    * 5x5 local mean to retain narrow supported obstacles while reducing isolated noise. This is a
    * demonstration policy, NOT a safety controller; it has no robot footprint or stopping model.
    *
    * @throws IllegalArgumentException
    *   if the thresholds are not finite, positive and ordered (`dangerPixels <= blockedPixels`), or the map
    *   is narrower than 3 px.
    * @throws java.lang.IllegalStateException
    *   if `disparity` has been closed.
    * @throws CvError.NativeCall
    *   if a native step fails.
    */
  def steerMeasured(disparity: DisparityMeasurement, dangerPixels: Double, blockedPixels: Double): Guidance =
    require(
      dangerPixels.isFinite && dangerPixels > 0 && blockedPixels.isFinite && blockedPixels >= dangerPixels,
      s"pixel thresholds must be finite, positive and ordered, got danger $dangerPixels and " +
        s"blocked $blockedPixels"
    )
    requireSteerableWidth(disparity.width)
    val measured = disparity.borrowPixels
    val validity = disparity.borrowValidity
    // The measurement's own buffers are only read: the float map converts into a fresh owned Mat, so no
    // clone of either buffer is needed per frame. Normalize to [0, 1] before box-filtering so a large
    // `blockedPixels` cannot overflow the 5x5 sum in CV_64F.
    Cv.orThrow("Navigator.steerMeasured"):
      Managed.use(Mat()): pixels =>
        Managed.use(Mat()): invalid =>
          measured.convertTo(pixels, CvType.CV_64F)
          Core.bitwise_not(validity, invalid)
          Imgproc.threshold(
            pixels,
            pixels,
            blockedPixels,
            blockedPixels,
            Imgproc.THRESH_TRUNC
          )
          Core.divide(pixels, CvScalar(blockedPixels), pixels)
          Mats.fill(pixels, CvScalar(1.0), invalid)
          guidance(pixels, dangerPixels / blockedPixels, 1.0, 1.0, "Navigator.steerMeasured")

  /** Suggests steering from an 8-bit display map. Thresholds remain brightness fractions, NOT distances. Uses
    * the strongest 5x5 local mean (smaller on tiny bands), rather than a whole-band mean. Display
    * normalization is scene-relative: prefer [[steerMeasured]] for stable pixel-disparity thresholds. This
    * memoryless demonstration heuristic is not a safety controller.
    *
    * @param dangerNearness
    *   how near (`0`…`1`) something in the centre must be before it triggers a turn.
    * @param blockedNearness
    *   the near-ness at which a third counts as impassable; if both sides are blocked, [[Steering.Stop]].
    * @throws IllegalArgumentException
    *   if either nearness is outside `[0, 1]`, or the map is empty, not 8-bit, narrower than 3 px, or has 2
    *   channels (neither grey nor convertible to grey).
    * @throws CvError.NativeCall
    *   if a native step fails.
    */
  def steer(disparity: Image, dangerNearness: Double = 0.55, blockedNearness: Double = 0.8): Guidance =
    require(
      dangerNearness >= 0 && dangerNearness <= 1,
      s"dangerNearness must be in [0, 1], got $dangerNearness"
    )
    require(
      blockedNearness >= 0 && blockedNearness <= 1,
      s"blockedNearness must be in [0, 1], got $blockedNearness"
    )
    val mat = disparity.mat
    require(
      !mat.empty() && mat.depth() == CvType.CV_8U,
      s"steer needs a non-empty 8-bit map, got ${CvType.typeToString(mat.`type`())}" +
        (if mat.empty() then " (empty)" else "")
    )
    // `guidance` only reads its input, so a single-channel map is used as-is instead of cloned.
    Mats.withGrayscale(mat)(gray =>
      guidance(gray, dangerNearness, blockedNearness, MaxByteScale, "Navigator.steer")
    )

  private val BandCount = 3
  private val MaxByteScale = 255.0

  /** Below three columns the thirds collapse: width 1/2 give a right band of negative or zero width, which is
    * a raw CvException from submat, not a steering answer. A real disparity map is hundreds of px wide.
    */
  private def requireSteerableWidth(width: Int): Unit =
    require(width >= BandCount, s"steer needs a disparity map at least $BandCount px wide, got ${width}px")

  /** Reads `mat` (borrowed, never written) into a [[Guidance]]. */
  private def guidance(
      mat: Mat,
      dangerNearness: Double,
      blockedNearness: Double,
      scale: Double,
      operation: String
  ): Guidance =
    val width = mat.cols
    val height = mat.rows
    requireSteerableWidth(width)
    val third = width / BandCount

    val left = bandNearness(mat, 0, third, height, scale, operation)
    val centre = bandNearness(mat, third, third * 2, height, scale, operation)
    val right = bandNearness(mat, third * 2, width, height, scale, operation)

    val steering =
      if centre < dangerNearness then Steering.Straight // clear ahead
      else if math.min(left, right) >= blockedNearness then Steering.Stop // boxed in
      else if left < right then Steering.Left // turn toward the clearer side
      else Steering.Right

    Guidance(steering, 1.0 - centre, left, centre, right)

  private def bandNearness(
      mat: Mat,
      x0: Int,
      x1: Int,
      height: Int,
      scale: Double,
      operation: String
  ): Double =
    val value = Cv.orThrow(operation):
      Managed.use(mat.submat(Rect(x0, 0, x1 - x0, height).toCv)): band =>
        Managed.use(Mat()): local =>
          // Fixed local support, not whole-band dilution or a noise-sensitive single-pixel maximum.
          Imgproc.boxFilter(
            band,
            local,
            CvType.CV_64F,
            CvSize(math.min(LocalWindow, band.cols), math.min(LocalWindow, band.rows)),
            CvPoint(-1, -1),
            true,
            Core.BORDER_DEFAULT | Core.BORDER_ISOLATED
          )
          Core.minMaxLoc(local).maxVal / scale
    if value >= 1.0 - SaturationEpsilon then 1.0 else math.max(0.0, value)
