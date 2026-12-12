package scalacv.vision

import org.opencv.calib3d.Calib3d
import org.opencv.core.{CvType, Mat, MatOfPoint2f, Point as CvPoint}

import scalacv.*

/** The camera's motion between two frames: a 3×3 rotation and a translation direction, with the inlier count.
  *
  * From a single camera the translation is only known **up to scale** (you cannot tell a small nearby motion
  * from a large distant one), so `translation` is a unit direction, not metres. Fuse it with wheel odometry,
  * IMU, or a known baseline to recover scale.
  *
  * Construction copies both sequences, so a `Seq` over mutable storage cannot be edited after validation;
  * `copy` stores its arguments by reference.
  */
final case class CameraMotion(rotation: Seq[Seq[Double]], translation: Seq[Double], inliers: Int):

  /** The first-camera-frame to second-camera-frame mapping: `x_2 = R * x_1 + t`.
    *
    * Translation from [[VisualOdometry.estimate]] is a unit direction, NOT a metric displacement. This view
    * does not recover scale: choose a common scale before transforming metric landmarks or composing with
    * metric [[CameraPose]]/[[Pose3D]] transforms. The original direction is not normalised or otherwise
    * changed by this wrapper.
    */
  val transform: RigidTransform = RigidTransform(rotation, translation)

object CameraMotion:

  /** Builds and validates a motion, copying both sequences so later edits to the caller's storage cannot
    * bypass the construction-time checks. `Vector.toVector` is the identity, so the common path allocates
    * nothing.
    */
  def apply(rotation: Seq[Seq[Double]], translation: Seq[Double], inliers: Int): CameraMotion =
    new CameraMotion(rotation.map(_.toVector).toVector, translation.toVector, inliers)

  // An explicit companion drops the compiler's synthetic `toString`; restated so `CameraMotion.toString` still
  // answers the bare type name, as it did before `apply` was written out.
  override def toString: String = "CameraMotion"

/** Monocular visual odometry — estimating how the camera moved between two frames from matched point
  * correspondences, via the essential matrix and `recoverPose`.
  *
  * Pair it with [[OpticalFlow]] (track points frame to frame) or [[Features]] (detect and match): those give
  * the correspondences, this turns them into motion. Chaining the per-frame motions is dead-reckoning
  * odometry; making it drift-free SLAM needs a back end (keyframes, loop closure, bundle adjustment) that is
  * beyond OpenCV — see the navigation guide.
  */
object VisualOdometry:

  // The solver's minimal case: the five-point essential-matrix algorithm.
  private val MinCorrespondences = 5
  // Pixel displacement below which every pair counts as unmoved: translation is then unobservable.
  private val StaticTolerance = 1e-6
  private val RansacConfidence = 0.999
  private val RansacIterations = 1000
  // Median rotation-compensated normalized parallax, in radians: a heuristic observability gate, not a
  // confidence interval or metric translation accuracy.
  private val MinMedianParallax = 0.001
  // Squared-distance bound under which two equal-support candidates are the same motion.
  private val AmbiguityTolerance = 1e-4

  /** Estimates the camera motion that carries the `from` points to the `to` points (same length, matched
    * order), given the camera [[Intrinsics]]. `None` when there are too few correspondences (< 5) or the
    * geometry is degenerate, translation unobservable, or supported essential candidates are ambiguous. See
    * [[estimateCandidates]] for the support/parallax policy and minimal-input alternatives.
    *
    * @param intrinsics
    *   the pinhole camera model — use [[Intrinsics.approx]] when the camera is uncalibrated.
    * @throws IllegalArgumentException
    *   if `from` and `to` differ in length. A native solver failure is reported as `None`, never thrown.
    */
  def estimate(from: Seq[Point], to: Seq[Point], intrinsics: Intrinsics): Option[CameraMotion] =
    val ranked = estimateCandidates(from, to, intrinsics)
    ranked.headOption.filter: best =>
      !ranked.drop(1).exists(other => other.inliers == best.inliers && materiallyDifferent(other, best))

  private def squaredDistance(a: Seq[Double], b: Seq[Double]): Double =
    a.lazyZip(b).map((x, y) => (x - y) * (x - y)).sum

  /** Whether two candidates describe different motions: translation or rotation differs beyond tolerance. */
  private def materiallyDifferent(a: CameraMotion, b: CameraMotion): Boolean =
    squaredDistance(a.translation, b.translation) > AmbiguityTolerance ||
      squaredDistance(a.rotation.flatten, b.rotation.flatten) > AmbiguityTolerance

  /** Supported pose hypotheses, strongest support first. Five-point input often has several equally supported
    * solutions: these are alternatives, NOT independent measured motions. [[estimate]] returns None on
    * materially different equal-support alternatives; a caller may disambiguate with more points or external
    * motion priors. Requires five cheirality inliers and median rotation-compensated normalized parallax >
    * 0.001 (a heuristic observability threshold). Distortion and the RANSAC mask are respected. A native
    * solver failure is reported as no candidates, never thrown.
    *
    * @throws IllegalArgumentException
    *   if `from` and `to` differ in length.
    */
  def estimateCandidates(from: Seq[Point], to: Seq[Point], intrinsics: Intrinsics): Seq[CameraMotion] =
    require(from.size == to.size, s"from and to must be the same length, got ${from.size} and ${to.size}")
    if !observable(from, to) then Seq.empty
    else
      Cv.attempt("visual odometry") {
        Managed.scope: own =>
          val camera = own(intrinsics.cameraMatrix)
          val distortion = own(intrinsics.distCoeffs)
          val a = undistort(from, camera, distortion, own)
          val b = undistort(to, camera, distortion, own)
          val identity = own(Mat.eye(3, 3, CvType.CV_64F))
          val robustMask = own(Mat())
          val essential = own(
            Calib3d.findEssentialMat(
              a,
              b,
              identity,
              Calib3d.RANSAC,
              RansacConfidence,
              1.0 / math.min(intrinsics.fx, intrinsics.fy),
              RansacIterations,
              robustMask
            )
          )
          if essential.empty || essential.cols != 3 || essential.rows % 3 != 0 then Seq.empty
          else
            // Read back once per estimate, not once per candidate: `recoverPose` only reads `a` and `b`.
            val normalized = Correspondences(a, b, a.toArray, b.toArray)
            val candidates = (0 until essential.rows by 3).flatMap: row =>
              recoveredMotion(essential, row, robustMask, normalized, identity)
            candidates.sortBy(-_.inliers)
      }.getOrElse(Seq.empty) // solvers CV_Assert on degenerate input: that means no candidates

  private def undistort(
      points: Seq[Point],
      camera: Mat,
      distortion: org.opencv.core.MatOfDouble,
      own: Managed.Scope
  ): MatOfPoint2f =
    val src = own(MatOfPoint2f())
    src.fromArray(points.map(_.toCv)*)
    val dst = own(MatOfPoint2f())
    Calib3d.undistortPoints(src, dst, camera, distortion)
    dst

  /** Whether the pairs can pin down a motion at all: enough finite, distinct points on each side, and at
    * least one pair that actually moved (otherwise translation is unobservable).
    */
  private def observable(from: Seq[Point], to: Seq[Point]): Boolean =
    !(from.size < MinCorrespondences || !from.forall(_.isFinite) || !to.forall(_.isFinite) ||
      from.distinct.size < MinCorrespondences || to.distinct.size < MinCorrespondences ||
      from.lazyZip(to).forall((a, b) => math.hypot(a.x - b.x, a.y - b.y) < StaticTolerance))

  /** The undistorted point pairs of one estimate, both as the native Mats the solver takes and as the arrays
    * the parallax gate reads.
    */
  private final class Correspondences(
      val fromMat: MatOfPoint2f,
      val toMat: MatOfPoint2f,
      val from: Array[CvPoint],
      val to: Array[CvPoint]
  )

  private def recoveredMotion(
      essential: Mat,
      row: Int,
      robustMask: Mat,
      points: Correspondences,
      identity: Mat
  ): Option[CameraMotion] =
    Managed.scope: candidateOwn =>
      val e = candidateOwn(essential.rowRange(row, row + 3))
      val mask = candidateOwn(robustMask.clone())
      val rotation = candidateOwn(Mat())
      val translation = candidateOwn(Mat())
      val support =
        Calib3d.recoverPose(e, points.fromMat, points.toMat, identity, rotation, translation, mask)
      if support < MinCorrespondences || rotation.rows < 3 || rotation.cols < 3 || translation.rows < 3 then
        None
      else
        val r = Mats.readMatrix(rotation, 3, 3)
        val t = Mats.readColumn(translation, 3)
        val parallax =
          inlierParallax(r, points, inlierFlags(mask, math.min(points.from.length, points.to.length)))
        val usable = r.flatten.forall(_.isFinite) && t.forall(_.isFinite) && parallax.nonEmpty && {
          java.util.Arrays.sort(parallax)
          val median = parallax(parallax.length / 2)
          median.isFinite && median > MinMedianParallax
        }
        if !usable then None
        else
          try Some(CameraMotion(r, t, support))
          catch case _: IllegalArgumentException => None

  /** Whether each of the first `count` rows of the `N x 1` recovery mask marks an inlier. A continuous
    * single-channel `CV_8U` mask, the shape `recoverPose` writes, is read in one native call; any other shape
    * falls back to a per-element read.
    */
  private def inlierFlags(mask: Mat, count: Int): Int => Boolean =
    if mask.depth == CvType.CV_8U && mask.channels == 1 && mask.cols == 1 && mask.isContinuous &&
      mask.rows >= count
    then
      val bytes = new Array[Byte](mask.rows)
      mask.get(0, 0, bytes)
      i => bytes(i) != 0
    else i => i < mask.rows && mask.cols >= 1 && Option(mask.get(i, 0)).exists(a => a.nonEmpty && a(0) != 0)

  /** The rotation-compensated normalized displacement of each inlier pair, in point order. The rotated ray is
    * summed in the same order as a `Seq.sum` over `r(k) zip (x, y, 1)`, so results are bit-identical to it.
    */
  private def inlierParallax(
      r: Seq[Seq[Double]],
      points: Correspondences,
      isInlier: Int => Boolean
  ): Array[Double] =
    val rows = r.map(_.toArray).toArray
    def rotated(k: Int, x: Double, y: Double): Double = rows(k)(0) * x + rows(k)(1) * y + rows(k)(2) * 1.0
    points.from
      .zip(points.to)
      .zipWithIndex
      .collect:
        case ((p, q), i) if isInlier(i) =>
          val z = rotated(2, p.x, p.y)
          if z > 0 then math.hypot(rotated(0, p.x, p.y) / z - q.x, rotated(1, p.x, p.y) / z - q.y)
          else Double.NaN
      .filter(_.isFinite)
