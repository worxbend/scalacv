package scalacv

import org.opencv.calib3d.Calib3d
import org.opencv.core.{Mat, MatOfPoint2f, MatOfPoint3f}

/** Which method OpenCV's `solvePnP` should use — the typed replacement for its `SOLVEPNP_*` int flags.
  *
  * The choice is not cosmetic: each solver has its own degenerate-input behaviour (some answer `ok = false`,
  * some abort with a native `CV_Assert` — see `Pnp.solve`), so the flag is part of a call site's error story
  * and deserves a name, not a number. This is a subset of OpenCV's solvers, not its full catalog. See
  * https://docs.opencv.org/4.x/d5/d1f/calib3d_solvePnP.html for each solver's point-count and geometry
  * requirements; in particular, DLS and UPnP are fallback aliases in OpenCV, not distinct robust estimators.
  */
enum PnpSolver(val cvValue: Int):

  /** Levenberg-Marquardt refinement of a DLT estimate — the general default. Aborts natively on four or five
    * non-coplanar points ("needs at least 6 points"), so pair it with a `Left`-tolerant caller.
    */
  case Iterative extends PnpSolver(Calib3d.SOLVEPNP_ITERATIVE)

  /** Efficient PnP — O(n) EPnP with no refinement pass. The usual choice for real-time pose from four or more
    * points (head pose from five landmarks).
    */
  case EPnP extends PnpSolver(Calib3d.SOLVEPNP_EPNP)

  /** OpenCV's DLS flag currently falls back to EPnP because the DLS implementation is broken. Prefer `EPnP`;
    * this flag does not add refinement or reject mismatched correspondences.
    */
  case DLS extends PnpSolver(Calib3d.SOLVEPNP_DLS)

  /** OpenCV's UPnP flag currently falls back to EPnP because its implementation is broken. It does not
    * estimate focal length in that fallback; prefer `EPnP` with calibrated [[Intrinsics]].
    */
  case UPnP extends PnpSolver(Calib3d.SOLVEPNP_UPNP)

  /** Infinitesimal plane-based pose — at least four coplanar points, not necessarily a square. */
  case IPPE extends PnpSolver(Calib3d.SOLVEPNP_IPPE)

  /** IPPE specialised to a square — faster and steadier on a flat tag; the marker-AR solver. */
  case IppeSquare extends PnpSolver(Calib3d.SOLVEPNP_IPPE_SQUARE)

  /** Globally optimal SQPnP, with at least three point correspondences. */
  case SQPnP extends PnpSolver(Calib3d.SOLVEPNP_SQPNP)

/** The shared `solvePnP` ceremony.
  *
  * Every absolute-pose recovery — a marker's pose, a head's orientation, the camera's own localization — runs
  * the same six-Mat ritual: wrap the object and image points, own the camera matrix and the distortion
  * coefficients, own the rvec/tvec outputs, solve, and decode the outputs *before* the scope releases them.
  * Written once here so the ownership story and the `Cv.attempt` guard live in one place; each caller keeps
  * only what actually differs — the solver and the decode.
  */
private[scalacv] object Pnp:

  /** Distinct correspondences SQPnP needs; every other solver needs [[MinPointsDefault]]. */
  private val MinPointsSqPnP = 3

  /** Distinct correspondences the non-SQPnP solvers need. */
  private val MinPointsDefault = 4

  /** How far in front of the camera (camera-frame `z`, in object units) a point must lie to count. */
  private val InFrontEpsilon = 1e-9

  /** The squared normal length below which a set of points is treated as collinear (rank < 2). */
  private val RankEpsilon = 1e-12

  /** The RMS reprojection error, in pixels, the gate always tolerates however small the points' span. */
  private val ReprojectionFloorPx = 8.0

  /** The RMS reprojection error tolerated as a fraction of the image points' diagonal span. */
  private val ReprojectionSpanFraction = 0.05

  /** Runs `solvePnP` for `objectPoints`/`imagePoints` under `intrinsics` with `solver`, decoding with
    * `decode` while the output Mats (and the scope owning them) are still alive. `decode` receives the scope
    * so it can own any further Mats the decode itself needs (a rotation matrix, the RQ decomposition's factor
    * sinks).
    *
    * The result is two-level on purpose: `Left` when the solver *throws* — some solvers abort with a native
    * `CV_Assert` on degenerate input instead of returning `ok = false`, and that arrives as a CvException,
    * not even a [[CvError]] — `Right(None)` when the solver declines (`ok = false`), and `Right(Some(…))`
    * with the decoded pose otherwise. The caller picks the policy: fold the `Left` into `None` where the
    * contract is "`None` on failure" (`HeadPose.estimate`, `Localizer.locate`), or rethrow it where a native
    * failure is a bug worth naming (`Ar.estimatePose`).
    * @throws IllegalArgumentException
    *   if `objectPoints` and `imagePoints` have different lengths.
    */
  def solve[A](
      objectPoints: Seq[Point3],
      imagePoints: Seq[Point],
      intrinsics: Intrinsics,
      solver: PnpSolver = PnpSolver.Iterative
  )(decode: (Managed.Scope, Mat, Mat) => A): Either[CvError, Option[A]] =
    require(
      objectPoints.size == imagePoints.size,
      s"need one image point per object point, got ${objectPoints.size} object and " +
        s"${imagePoints.size} image points"
    )
    if !isWellPosed(objectPoints, imagePoints, solver) then Right(None)
    else
      // The whole scope runs inside the attempt: staging the intrinsics, the output vectors and the point
      // Mats is native work that can fail too, and so can the scope's releases.
      Cv.attempt(s"solvePnP($solver)"):
        Managed.scope: own =>
          val camera = own(intrinsics.cameraMatrix)
          val distortion = own(intrinsics.distCoeffs)
          val rvec = own(Mat())
          val tvec = own(Mat())
          val obj = own(MatOfPoint3f())
          obj.fromArray(objectPoints.iterator.map(_.toCv).toArray*)
          val img = own(MatOfPoint2f())
          img.fromArray(imagePoints.iterator.map(_.toCv).toArray*)
          val ok = Calib3d.solvePnP(obj, img, camera, distortion, rvec, tvec, false, solver.cvValue)
          val accepted = ok && Mats.readColumn(rvec, 3).forall(_.isFinite) &&
            Mats.readColumn(tvec, 3).forall(_.isFinite) &&
            isPoseAcceptable(own, obj, rvec, tvec, camera, distortion, imagePoints)
          Option.when(accepted)(decode(own, rvec, tvec))

  private def fitsFloat32(p: Point3): Boolean =
    p.x.toFloat.isFinite && p.y.toFloat.isFinite && p.z.toFloat.isFinite

  private def fitsFloat32(p: Point): Boolean =
    p.x.toFloat.isFinite && p.y.toFloat.isFinite

  private def isWellPosed(objectPoints: Seq[Point3], imagePoints: Seq[Point], solver: PnpSolver): Boolean =
    if !objectPoints.forall(fitsFloat32) || !imagePoints.forall(fitsFloat32) then false
    else
      val world = objectPoints.map(p => Vector(p.x, p.y, p.z))
      val pixels = imagePoints.map(p => Vector(p.x, p.y, 0.0))
      val minimum = if solver == PnpSolver.SQPnP then MinPointsSqPnP else MinPointsDefault
      world.distinct.size >= minimum && pixels.distinct.size >= minimum &&
      hasPlane(world) && hasPlane(pixels)

  /** Whether the solved pose puts every point in front of the camera and reprojects onto `imagePoints`. */
  private def isPoseAcceptable(
      own: Managed.Scope,
      obj: MatOfPoint3f,
      rvec: Mat,
      tvec: Mat,
      camera: Mat,
      distortion: org.opencv.core.MatOfDouble,
      imagePoints: Seq[Point]
  ): Boolean =
    val rotation = own(Mat())
    Calib3d.Rodrigues(rvec, rotation)
    val r = Mats.readMatrix(rotation, 3, 3)
    val t = Mats.readColumn(tvec, 3)
    val inFront =
      obj.toArray.forall(p => r(2)(0) * p.x + r(2)(1) * p.y + r(2)(2) * p.z + t(2) > InFrontEpsilon)
    val projected = own(MatOfPoint2f())
    Calib3d.projectPoints(obj, rvec, tvec, camera, distortion, projected)
    inFront && withinReprojectionGate(projected, imagePoints)

  // Require rank >= 2, not rank 3: planar markers are a supported and important case.
  private def hasPlane(points: Seq[Vector[Double]]): Boolean =
    if points.size < 3 || !points.flatten.forall(_.isFinite) then false
    else
      val origin = points.head
      val offsets = points.map(p => p.zip(origin).map(_ - _))
      val scale = offsets.flatten.map(math.abs).max
      if !scale.isFinite || scale == 0 then false
      else
        val normalized = offsets.map(_.map(_ / scale))
        val axis = normalized.maxBy(v => v.map(x => x * x).sum)
        normalized.exists: v =>
          val normal = RigidTransform.cross(axis, v)
          RigidTransform.dot(normal, normal) > RankEpsilon

  /** Scaled RMS avoids squaring large residuals directly, which would otherwise overflow to `+Infinity`. */
  private def scaledRms(errors: Seq[Double]): Double =
    val maxError = errors.max
    if maxError == 0.0 then 0.0
    else
      val sumScaledSquares = errors.foldLeft(0.0): (acc, e) =>
        val scaled = e / maxError
        acc + scaled * scaled
      maxError * math.sqrt(sumScaledSquares / errors.size)

  /** Whether the reprojection error of `projected` against `pixels` passes the sanity gate. */
  private def withinReprojectionGate(projected: MatOfPoint2f, pixels: Seq[Point]): Boolean =
    val errors = projected.toArray.toSeq.zip(pixels).map((a, b) => math.hypot(a.x - b.x, a.y - b.y))
    // A generous generic sanity gate, not a metrology confidence interval. Callers needing tighter
    // accuracy must evaluate residuals under their own sensor/noise model.
    val span =
      if pixels.isEmpty then 0.0
      else math.hypot(pixels.map(_.x).max - pixels.map(_.x).min, pixels.map(_.y).max - pixels.map(_.y).min)
    val gate = math.max(ReprojectionFloorPx, span * ReprojectionSpanFraction)
    errors.nonEmpty && errors.forall(_.isFinite) && gate.isFinite && {
      val rmsError = scaledRms(errors)
      rmsError.isFinite && rmsError <= gate
    }
