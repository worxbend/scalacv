package scalacv.vision

import org.opencv.core.{CvType, Mat}

import scalacv.*

/** The binary change mask both frame comparisons share: a greyscale difference thresholded to 0/255, then
  * dilated so the fragments of one moving object merge into a single blob. [[Screen.diff]] and
  * [[MotionDetector.frameDifference]] both use it, so the two cannot drift apart on what counts as a change.
  */
private[vision] object ChangeMask:

  /** Dilation radius, in pixels, that merges nearby changed fragments into one blob. */
  val MergeRadius: Int = 2

  /** Checks a per-pixel change threshold: an 8-bit intensity delta, so `[0, 255]`. */
  def requireThreshold(threshold: Int): Unit =
    require(threshold >= 0 && threshold <= 255, s"threshold must be in [0, 255], got $threshold")

  /** Checks a blob noise gate, in pixels: it cannot be negative. */
  def requireMinArea(minArea: Int): Unit =
    require(minArea >= 0, s"minArea cannot be negative, got $minArea")

  /** Checks `mat` is 8-bit: the change threshold is an 8-bit intensity delta, and the contour step that reads
    * the mask accepts nothing wider. `what` names the frame in the message.
    */
  def requireEightBit(mat: Mat, what: String): Unit =
    require(mat.depth() == CvType.CV_8U, s"$what must be 8-bit, got ${CvType.typeToString(mat.`type`())}")

  /** Builds the change mask of `greyDiff` (borrowed) and lends it to `f`. Both intermediate Mats are released
    * when `f` returns or throws, the merged mask first.
    */
  def use[A](greyDiff: Mat, threshold: Int)(f: Mat => A): A =
    greyDiff
      .threshold(threshold.toDouble, 255)
      .image
      .use(mask => mask.dilate(radius = MergeRadius).use(f))
