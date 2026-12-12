package scalacv.vision

import org.opencv.core.{Core, DMatch, Mat, MatOfDMatch, MatOfKeyPoint}
import org.opencv.features2d.{BFMatcher, ORB}

import scalacv.*

/** One descriptor-to-descriptor correspondence: the two keypoint indices and how far apart the descriptors
  * are (Hamming distance for ORB — smaller is better).
  */
final case class FeatureMatch(queryIndex: Int, trainIndex: Int, distance: Float)

/** ORB keypoints and their binary descriptors for one image. Owns a native descriptor Mat, so it is
  * **caller-owned** — [[close]] it (or use `Using`).
  */
final class Descriptors private[scalacv] (
    val points: Seq[Point],
    private[scalacv] val descriptors: Managed[Mat]
) extends AutoCloseable:

  /** How many features were found. */
  def size: Int = points.size

  /** Whether no feature was found. */
  def isEmpty: Boolean = points.isEmpty

  /** Releases the native descriptor Mat. Idempotent. */
  def close(): Unit = descriptors.release()

/** ORB feature detection and matching — the recognition front end for localization and loop closure.
  *
  * Detect repeatable keypoints and their binary descriptors in each frame ([[detect]]), then match them
  * across frames ([[matches]]) to find what the camera is looking at again. With [[OpticalFlow]] and
  * [[VisualOdometry]] this is the visual front end of a SLAM/localization pipeline; the map and the global
  * optimisation that make it *SLAM* live in a back end beyond OpenCV — see the navigation guide.
  */
object Features:

  private given Releasable[ORB] = Releasable.nativeHandle
  private given Releasable[BFMatcher] = Releasable.nativeHandle

  /** The Hamming distance past which [[matches]] and [[countMatches]] drop a correspondence by default. */
  private[vision] val DefaultMaxMatchDistance: Float = 64f

  /** Detects up to `maxFeatures` ORB keypoints and computes their descriptors. The result owns native memory
    * — close it.
    *
    * @throws IllegalArgumentException
    *   if `maxFeatures` is not positive, or `image` has 2 channels (neither grey nor convertible to grey).
    * @throws CvError.NativeCall
    *   if OpenCV cannot create the ORB detector or detection fails.
    */
  def detect(image: Image, maxFeatures: Int = 500): Descriptors =
    require(maxFeatures > 0, s"maxFeatures must be positive, got $maxFeatures")
    Producing[Descriptors]: keep =>
      Mats.withGrayscale(image.mat): gray =>
        internal.NativeFactory
          .managed("ORB.create", "OpenCV returned no ORB detector")(ORB.create(maxFeatures))
          .use: orb =>
            Managed.use(MatOfKeyPoint()): keypoints =>
              val descriptors = Mat() // transferred to the returned Descriptors, so not released here
              // Until that transfer nobody else owns it, so a failure frees it here.
              Cleanup.releasingOnFailure(descriptors.release()):
                Managed.use(Mat()): noMask =>
                  Cv.orThrow("ORB.detectAndCompute")(
                    orb.detectAndCompute(gray, noMask, keypoints, descriptors)
                  )
                val points = keypoints.toArray.map(kp => Point.from(kp.pt)).toSeq
                keep(new Descriptors(points, Managed(descriptors)))

  /** Matches two descriptor sets with a brute-force Hamming matcher and cross-check (each match is mutually
    * best), keeps those within `maxDistance`, and returns them best (smallest distance) first.
    *
    * @throws CvError.NativeCall
    *   if OpenCV cannot create the matcher or matching fails.
    * @throws java.lang.IllegalStateException
    *   if either descriptor set is non-empty and has been closed.
    */
  def matches(
      a: Descriptors,
      b: Descriptors,
      maxDistance: Float = DefaultMaxMatchDistance
  ): Seq[FeatureMatch] =
    withMatches(a, b): matches =>
      matches.toSeq
        .filter(_.distance <= maxDistance)
        .sortBy(_.distance)
        .map(m => FeatureMatch(m.queryIdx, m.trainIdx, m.distance))

  /** Counts the same cross-checked correspondences as `matches(a, b, maxDistance).size`, without sorting or
    * constructing the immutable [[FeatureMatch]] results. Both descriptor sets are borrowed, not consumed.
    *
    * @throws CvError.NativeCall
    *   if OpenCV cannot create the matcher or matching fails.
    * @throws java.lang.IllegalStateException
    *   if either descriptor set is non-empty and has been closed.
    */
  def countMatches(a: Descriptors, b: Descriptors, maxDistance: Float = DefaultMaxMatchDistance): Int =
    withMatchCounter(maxDistance)(count => count(a, b))

  /** Lends `f` a counter equivalent to `countMatches(_, _, maxDistance)` that reuses one native matcher
    * across every pair it is asked about, instead of building one per pair. The matcher is created on the
    * first pair where both sides are non-empty (so an all-empty run creates none, as [[countMatches]] would)
    * and released when `f` returns. The counter must not escape `f`.
    */
  private[vision] def withMatchCounter[A](maxDistance: Float)(
      f: ((Descriptors, Descriptors) => Int) => A
  ): A =
    var shared: Option[Managed[BFMatcher]] = None
    def matcher(): BFMatcher =
      shared match
        case Some(m) => m.get
        case None =>
          val created = Managed(newMatcher())
          shared = Some(created)
          created.get
    def count(a: Descriptors, b: Descriptors): Int =
      if a.isEmpty || b.isEmpty then 0
      else matchWith(matcher(), a, b)(_.count(_.distance <= maxDistance))
    Cleanup.releasingAfter(shared.foreach(_.release()))(f(count))

  private def withMatches[A](a: Descriptors, b: Descriptors)(f: Array[DMatch] => A): A =
    if a.isEmpty || b.isEmpty then f(Array.empty[DMatch])
    else Managed(newMatcher()).use(matchWith(_, a, b)(f))

  private def newMatcher(): BFMatcher =
    internal.NativeFactory.createOrThrow("BFMatcher.create", "OpenCV returned no brute-force matcher")(
      BFMatcher.create(Core.NORM_HAMMING, true)
    )

  private def matchWith[A](matcher: BFMatcher, a: Descriptors, b: Descriptors)(f: Array[DMatch] => A): A =
    Managed.use(MatOfDMatch()): dm =>
      Cv.orThrow("BFMatcher.match")(matcher.`match`(a.descriptors.get, b.descriptors.get, dm))
      f(dm.toArray)
