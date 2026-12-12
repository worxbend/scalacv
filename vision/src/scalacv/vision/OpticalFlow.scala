package scalacv.vision

import org.opencv.core.{Mat, MatOfByte, MatOfFloat, MatOfPoint, MatOfPoint2f}
import org.opencv.imgproc.Imgproc
import org.opencv.video.Video as CvVideo

import scalacv.*

/** One tracked point across two frames: where it started, where it ended up, and whether the tracker kept
  * hold of it.
  */
final case class Track(from: Point, to: Point, found: Boolean):

  /** The point's motion vector between the frames. */
  def displacement: Point = Point(to.x - from.x, to.y - from.y)

  /** How far the point moved, in pixels. */
  def distance: Double = from.distanceTo(to)

/** Sparse optical flow — following points from one frame to the next.
  *
  * The tracking primitive under visual odometry and visual navigation: seed some good-to-track corners,
  * follow them frame to frame with pyramidal Lucas–Kanade, and read motion off the survivors. Combined with
  * [[Features]] and [[VisualOdometry]] it is the front end of a visual-SLAM pipeline (the back end — mapping,
  * loop closure, bundle adjustment — is beyond OpenCV; see the navigation guide).
  */
object OpticalFlow:

  /** The default cap on how many corners [[goodFeatures]] returns. */
  private[vision] inline val DefaultMaxPoints = 200

  /** The default Shi–Tomasi quality level, relative to the strongest corner, for [[goodFeatures]]. */
  private[vision] inline val DefaultQuality = 0.01

  /** The default minimum distance in pixels between two corners [[goodFeatures]] returns. */
  private[vision] inline val DefaultMinDistance = 7.0

  /** Good corners to track (Shi–Tomasi) — the usual seeds for [[track]].
    *
    * @throws IllegalArgumentException
    *   if `maxPoints` is not positive, `quality` is not finite and positive, `minDistance` is not finite and
    *   non-negative, or `image` has 2 channels (neither grey nor convertible to grey).
    * @throws CvError.NativeCall
    *   if corner detection fails natively.
    */
  def goodFeatures(
      image: Image,
      maxPoints: Int = DefaultMaxPoints,
      quality: Double = DefaultQuality,
      minDistance: Double = DefaultMinDistance
  ): Seq[Point] =
    require(maxPoints > 0, s"maxPoints must be positive, got $maxPoints")
    require(quality.isFinite && quality > 0, s"quality must be finite and positive, got $quality")
    require(
      minDistance.isFinite && minDistance >= 0,
      s"minDistance must be finite and non-negative, got $minDistance"
    )
    Mats.withGrayscale(image.mat)(gray => goodFeaturesGray(gray, maxPoints, quality, minDistance))

  /** [[goodFeatures]] on an already-grey `gray` (borrowed, `CV_8UC1`), with arguments already validated. */
  private[vision] def goodFeaturesGray(
      gray: Mat,
      maxPoints: Int = DefaultMaxPoints,
      quality: Double = DefaultQuality,
      minDistance: Double = DefaultMinDistance
  ): Seq[Point] =
    Managed.use(MatOfPoint()): corners =>
      Cv.orThrow("goodFeaturesToTrack")(
        Imgproc.goodFeaturesToTrack(gray, corners, maxPoints, quality, minDistance)
      )
      corners.toArray.map(Point.from).toSeq

  /** Follows `points` from `previous` to `current` with pyramidal Lucas–Kanade. The returned [[Track]]s are
    * in the same order as `points`; a point the tracker lost has `found == false` (ignore its `to`).
    *
    * @throws IllegalArgumentException
    *   if `points` is non-empty and either frame has 2 channels (neither grey nor convertible to grey).
    * @throws CvError.NativeCall
    *   if the optical-flow step fails natively (for example, frames of different sizes).
    */
  def track(previous: Image, current: Image, points: Seq[Point]): Seq[Track] =
    if points.isEmpty then Seq.empty
    else Mats.withGrayscale(previous.mat)(prevGray => trackFromGray(prevGray, current, points))

  /** [[track]] from an already-grey `prevGray` (borrowed) into `current`, which is greyed here. */
  private def trackFromGray(prevGray: Mat, current: Image, points: Seq[Point]): Seq[Track] =
    Mats.withGrayscale(current.mat)(currentGray => trackGray(prevGray, currentGray, points))

  /** [[track]] between two already-grey frames (both borrowed, `CV_8UC1`). */
  private[vision] def trackGray(prevGray: Mat, currentGray: Mat, points: Seq[Point]): Seq[Track] =
    // Indexed once: a caller's `Seq` may be a `List`, and the result loop below reads it by position.
    val seeds = points.toIndexedSeq
    if seeds.isEmpty then Seq.empty
    else
      require(
        seeds.forall(p => p.x.toFloat.isFinite && p.y.toFloat.isFinite),
        "OpticalFlow.track requires finite seed points within Float range"
      )
      // The whole scope runs inside orThrow, as in Pnp.solve: staging the seed points is native work that
      // can fail too, and so can the scope's releases.
      Cv.orThrow("calcOpticalFlowPyrLK"):
        Managed.scope: own =>
          val prevPts = own(MatOfPoint2f())
          prevPts.fromArray(seeds.map(_.toCv)*)
          val nextPts = own(MatOfPoint2f())
          val status = own(MatOfByte())
          // `err` carries the per-point matching error, which this API does not expose; the tracker still
          // needs somewhere to write it.
          val err = own(MatOfFloat())
          CvVideo.calcOpticalFlowPyrLK(prevGray, currentGray, prevPts, nextPts, status, err)
          val next = nextPts.toArray
          val kept = status.toArray
          seeds.indices.map(i => Track(seeds(i), Point.from(next(i)), kept(i) != 0))

  /** Seeds good features on `previous` and tracks them into `current` — the one-call form.
    *
    * @throws IllegalArgumentException
    *   if `previous` has 2 channels, or seeds are found in `previous` and `current` has 2 channels (neither
    *   grey nor convertible to grey).
    * @throws CvError.NativeCall
    *   if corner detection or the optical-flow step fails natively.
    */
  def track(previous: Image, current: Image): Seq[Track] =
    // `previous` is greyed once, for both seeding and tracking. No seeds: `current` is never touched.
    Mats.withGrayscale(previous.mat): prevGray =>
      val seeds = goodFeaturesGray(prevGray)
      if seeds.isEmpty then Seq.empty else trackFromGray(prevGray, current, seeds)
