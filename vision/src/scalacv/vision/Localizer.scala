package scalacv.vision

import scala.annotation.targetName

import scalacv.*

/** A camera's absolute pose: the 3×3 rotation and 3-vector translation that map world points into the camera
  * frame (`x_cam = R·x_world + t`).
  *
  * Construction copies both sequences, so a `Seq` over mutable storage cannot be edited after validation;
  * `copy` stores its arguments by reference.
  */
final case class CameraPose(rotation: Seq[Seq[Double]], translation: Seq[Double]):

  /** The validated world-to-camera mapping, in the map's units. No native resources are retained. */
  val transform: RigidTransform = RigidTransform(rotation, translation)

  /** The camera's position in world coordinates, `-Rᵀ·t`. */
  def position: Seq[Double] = transform.inverse.translation

  /** [[position]] as a [[Point3]], in the map's units. */
  def location: Point3 =
    val world = position
    Point3(world(0), world(1), world(2))

object CameraPose:

  /** Builds and validates a pose, copying both sequences so later edits to the caller's storage cannot bypass
    * the construction-time checks. `Vector.toVector` is the identity, so the common path allocates nothing.
    */
  def apply(rotation: Seq[Seq[Double]], translation: Seq[Double]): CameraPose =
    new CameraPose(rotation.map(_.toVector).toVector, translation.toVector)

  /** Wraps a world-to-camera transform in the map's units. */
  def fromTransform(transform: RigidTransform): CameraPose =
    CameraPose(transform.rotation, transform.translation)

/** Absolute localization — where the camera is, given a map of known 3D points and their matches in the
  * current frame.
  *
  * This is the "I recognise these landmarks, so I must be *here*" step: match the frame's [[Features]] to a
  * map, then hand the 3D↔2D correspondences here and `solvePnP` recovers the 6-DoF pose. Unlike
  * [[VisualOdometry]] (relative, up-to-scale, drifts), this is absolute and metric — it is what stops a SLAM
  * trajectory from drifting once a map exists.
  */
object Localizer:

  /** The camera pose from `worldPoints` (3D map points) and their `imagePoints` (matched 2D projections), via
    * `solvePnP`.
    *
    * How many correspondences are needed depends on the shape of the map points, because this uses OpenCV's
    * default iterative solver: four are enough when the world points are coplanar (they all lie on one flat
    * surface, such as a wall or a floor), but six are needed when they are not, since the non-planar
    * initialiser is a direct linear transform that has no solution below six points. OpenCV decides which of
    * the two cases applies, so scalacv does not try to predict it.
    *
    * Returns `None`, rather than throwing, whenever the correspondences cannot yield a pose: fewer than four,
    * four or five non-coplanar ones, nonfinite/collapsed/collinear inputs, or a refused/invalid solution.
    * Acceptance requires independent correspondences, positive depth for every point and reprojection RMS no
    * larger than max(8 pixels, 5% of the image-point bounding-box diagonal). This generous sanity gate
    * preserves planar localization; it is not a sensor-specific confidence or accuracy guarantee.
    *
    * @param intrinsics
    *   the pinhole camera model, including any lens distortion — use [[Intrinsics.approx]] when uncalibrated.
    * @throws IllegalArgumentException
    *   if `worldPoints` and `imagePoints` differ in length.
    */
  @targetName("locatePoints")
  def locate(
      worldPoints: Seq[Point3],
      imagePoints: Seq[Point],
      intrinsics: Intrinsics
  ): Option[CameraPose] =
    require(
      worldPoints.size == imagePoints.size,
      s"need one image point per world point, got ${worldPoints.size} and ${imagePoints.size}"
    )
    // The solvePnP block runs inside Cv.attempt (via Pnp.solve, which also owns and frees every Mat)
    // because the default SOLVEPNP_ITERATIVE solver does not always answer with `ok = false`: on four or
    // five non-coplanar points it aborts inside its DLT initialiser with a native CV_Assert ("needs at
    // least 6 points"), which arrives here as a raw org.opencv.core.CvException. That is not even a
    // CvError, so a caller catching scalacv's own error type would miss it, and this method promises an
    // Option. Guarding by counting points instead was rejected: OpenCV decides planarity itself, by an
    // SVD on the point covariance, and a re-implemented threshold would disagree with it on near-planar
    // inputs and let the same assertion through.
    Pnp
      .solve(
        worldPoints,
        imagePoints,
        intrinsics,
        PnpSolver.Iterative
      ) { (_, rvec, tvec) =>
        // Copy solver outputs before the Pnp scope closes; SO(3) conversion is shared pure geometry.
        CameraPose.fromTransform(
          RigidTransform.fromRotationVector(Mats.readColumn(rvec, 3), Mats.readColumn(tvec, 3))
        )
      }
      .toOption
      .flatten

  /** The camera pose from `worldPoints` (3D map points as `(x, y, z)` tuples) and their `imagePoints` — the
    * tuple form of the `Seq[Point3]` overload, which documents the solver, the acceptance gate and every case
    * that answers `None`.
    *
    * @param intrinsics
    *   the pinhole camera model, including any lens distortion — use [[Intrinsics.approx]] when uncalibrated.
    * @throws IllegalArgumentException
    *   if `worldPoints` and `imagePoints` differ in length.
    */
  def locate(
      worldPoints: Seq[(Double, Double, Double)],
      imagePoints: Seq[Point],
      intrinsics: Intrinsics
  ): Option[CameraPose] =
    locate(worldPoints.map((x, y, z) => Point3(x, y, z)), imagePoints, intrinsics)
