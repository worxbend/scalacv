package scalacv.vision

import org.opencv.calib3d.Calib3d
import org.opencv.core.{Mat, MatOfPoint2f, MatOfPoint3f}

import scalacv.*

/** An object-to-camera pose: `x_camera = R * x_object + t`.
  *
  * `rvec` is a Rodrigues axis-angle vector in radians; `tvec` uses the object's units (metres for a
  * metre-sized marker). The constructor/accessors stay in OpenCV's familiar vector representation;
  * [[transform]] supplies shared immutable geometry math without allocating native resources.
  *
  * Construction copies both vectors, so a `Seq` over mutable storage cannot be edited after validation;
  * `copy` stores its arguments by reference.
  *
  * @throws IllegalArgumentException
  *   if `rvec` or `tvec` is not exactly three finite components.
  */
final case class Pose3D(rvec: Seq[Double], tvec: Seq[Double]):

  /** The same object-to-camera mapping as immutable, validated geometry. */
  val transform: RigidTransform = RigidTransform.fromRotationVector(rvec, tvec)

  /** Straight-line distance from camera to object, in the marker's units. */
  def distance: Double = transform.translationNorm

object Pose3D:

  /** Builds and validates a pose, copying both vectors so later edits to the caller's storage cannot bypass
    * the construction-time checks. `Vector.toVector` is the identity, so the common path allocates nothing.
    */
  def apply(rvec: Seq[Double], tvec: Seq[Double]): Pose3D = new Pose3D(rvec.toVector, tvec.toVector)

  /** Wraps an object-to-camera transform; Rodrigues vectors use the principal angle in `[0, pi]`. */
  def fromTransform(transform: RigidTransform): Pose3D =
    Pose3D(transform.rotationVector, transform.translation)

/** A detected marker together with the pose recovered for it — what `image.arMarkers` returns. */
final case class MarkerPose(marker: ArucoMarker, pose: Pose3D):
  export pose.distance
  def id: Int = marker.id

/** Marker-based augmented reality: recover a marker's 3D pose from its detected corners, then project model
  * geometry back onto the image to draw on top of it.
  *
  * The flow is the classic one. [[estimatePose]] runs `solvePnP` (with the square-planar `IPPE_SQUARE`
  * solver, which is both faster and more stable for a flat tag than the general iterative one) against the
  * four corners an [[Aruco]] detection gives you, yielding a [[Pose3D]]. [[project]] then maps any [[Point3]]
  * model — a set of axes, a cube — through that pose and the camera [[Intrinsics]] to pixel coordinates you
  * can draw with the ordinary [[Draw]] verbs. The high-level `image.drawMarkerAxes` and
  * `image.drawMarkerCube` wire all three steps together.
  */
object Ar:

  /** The canonical object points of a square marker of side `length`, centred at the origin in its own plane
    * (`z = 0`), ordered to match OpenCV's corner order: top-left, top-right, bottom-right, bottom-left.
    */
  private def markerObjectPoints(length: Double): Seq[Point3] =
    val h = length / 2.0
    Seq(Point3(-h, h, 0), Point3(h, h, 0), Point3(h, -h, 0), Point3(-h, -h, 0))

  /** Recovers `marker`'s pose relative to the camera. `markerLength` is the tag's real side length (in
    * whatever unit you want the pose expressed in — metres is conventional). `None` when the solver declines
    * or its result fails scalacv's sanity gate (see [[Localizer.locate]]), which for four coplanar corners is
    * rare but not impossible.
    *
    * Every Mat this needs is owned for the duration of the call and freed before it returns, on the throwing
    * path as well as the normal one — the returned [[Pose3D]] is plain `Seq[Double]`, so nothing native
    * escapes and the caller has nothing to release.
    *
    * @throws IllegalArgumentException
    *   if the marker does not have four corners or `markerLength` is not finite and positive.
    * @throws CvError.NativeCall
    *   if OpenCV's `solvePnP` fails natively.
    */
  def estimatePose(marker: ArucoMarker, markerLength: Double, intrinsics: Intrinsics): Option[Pose3D] =
    // The two preconditions stay above the first acquisition, so a rejected marker throws while there is
    // still nothing native to free.
    require(marker.corners.size == 4, s"a marker pose needs four corners, got ${marker.corners.size}")
    require(
      markerLength.isFinite && markerLength > 0,
      s"markerLength must be finite and positive, got $markerLength"
    )
    // A native failure is rethrown as a CvError here, where HeadPose.estimate folds it to None:
    // IPPE_SQUARE on four coplanar corners has no degenerate-input trap worth hiding.
    Pnp
      .solve(
        markerObjectPoints(markerLength),
        marker.corners,
        intrinsics,
        PnpSolver.IppeSquare
      ) { (_, rvec, tvec) =>
        // readColumn copies the rotation and translation out into Seq[Double] before rvec/tvec are released.
        Pose3D(Mats.readColumn(rvec, 3), Mats.readColumn(tvec, 3))
      }
      .getOrThrow

  /** Projects model `points` (in the marker's frame) to pixel coordinates through `pose` and the camera.
    *
    * As with [[estimatePose]], every Mat is owned for the duration of the call and freed before it returns,
    * including when a native call or an allocation throws; the returned [[Point]]s are copies.
    *
    * @throws IllegalArgumentException
    *   if any point in `points` has a non-finite coordinate or exceeds `Float` range.
    * @throws CvError.NativeCall
    *   if `projectPoints` fails natively.
    */
  def project(points: Seq[Point3], pose: Pose3D, intrinsics: Intrinsics): Seq[Point] =
    projectVectors(points, pose.rvec, pose.tvec, intrinsics)

  /** Projects source-frame points through an object-to-camera transform. Translation and points must use the
    * same units; a monocular motion direction needs scale recovery before metric projection. Native
    * conversion and ownership are scoped exactly as in the [[Pose3D]] overload.
    *
    * @throws IllegalArgumentException
    *   if any point in `points` has a non-finite coordinate or exceeds `Float` range.
    * @throws CvError.NativeCall
    *   if `projectPoints` fails natively.
    */
  def project(points: Seq[Point3], transform: RigidTransform, intrinsics: Intrinsics): Seq[Point] =
    projectVectors(points, transform.rotationVector, transform.translation, intrinsics)

  private def inFloatRange(p: Point3): Boolean =
    p.x.toFloat.isFinite && p.y.toFloat.isFinite && p.z.toFloat.isFinite

  private def projectVectors(
      points: Seq[Point3],
      rotationVector: Seq[Double],
      translation: Seq[Double],
      intrinsics: Intrinsics
  ): Seq[Point] =
    if points.isEmpty then Seq.empty
    else
      val firstBad = points.indexWhere(p => !inFloatRange(p))
      require(
        firstBad < 0,
        s"Ar.project: points($firstBad) must be finite and within Float range, got ${points(firstBad)}"
      )
      // The whole scope runs inside orThrow, as in Pnp.solve: staging the points, the intrinsics and the
      // pose vectors is native work that can fail too, and so can the scope's releases.
      Cv.orThrow("projectPoints"):
        Managed.scope: own =>
          val obj = own(MatOfPoint3f())
          obj.fromArray(points.map(_.toCv)*)
          val out = own(MatOfPoint2f())
          val camera = own(intrinsics.cameraMatrix)
          val dist = own(intrinsics.distCoeffs)
          val rvec = own(Mats.column(rotationVector))
          val tvec = own(Mats.column(translation))
          Calib3d.projectPoints(obj, rvec, tvec, camera, dist, out)
          // toArray copies the projected corners onto the JVM heap, so this must read `out` before the
          // scope releases it.
          out.toArray.map(Point.from).toSeq

  /** The shared marker-overlay skeleton: detects every marker pose in `image`, then paints `model` projected
    * through each pose, handing `draw` the target and the projected points in model order. Consumes `image`.
    */
  private[vision] def drawProjected(
      image: Image,
      intrinsics: Intrinsics,
      markerLength: Double,
      dictionary: ArucoDictionary,
      model: Seq[Point3]
  )(draw: (Mat, Seq[Point]) => Unit): Image =
    val poses = image.arMarkers(intrinsics, markerLength, dictionary)
    image.paint: m =>
      poses.foreach(mp => draw(m, project(model, mp.pose, intrinsics)))

  /** The eight corners of a `size`-sided cube resting on the marker plane (base on `z = 0`, rising toward the
    * camera), ordered base 0–3 then top 4–7 above them. Feed to [[project]] to draw a wireframe.
    */
  private[scalacv] def cubeCorners(size: Double): Seq[Point3] =
    val h = size / 2.0
    Seq(
      Point3(-h, -h, 0),
      Point3(h, -h, 0),
      Point3(h, h, 0),
      Point3(-h, h, 0),
      Point3(-h, -h, size),
      Point3(h, -h, size),
      Point3(h, h, size),
      Point3(-h, h, size)
    )

  /** The twelve edges of the cube from [[cubeCorners]], as index pairs. */
  private[scalacv] val cubeEdges: Seq[(Int, Int)] =
    Seq((0, 1), (1, 2), (2, 3), (3, 0), (4, 5), (5, 6), (6, 7), (7, 4), (0, 4), (1, 5), (2, 6), (3, 7))

/** The high-level marker-AR verbs on [[Image]]. Extension methods, not members of [[Image]], so the marker
  * pipeline lives next to [[Ar]] rather than in the image class; `import scalacv.vision.*` makes
  * `image.arMarkers(…)` and the overlays available.
  */
extension (img: Image)

  /** Detects every marker and recovers its 3D [[Pose3D]] in one step — the query behind marker AR.
    * `markerLength` is the tag's real side length (metres, conventionally); `intrinsics` is the camera model
    * ([[Intrinsics.approx]] if you have not calibrated). Markers the solver declines are dropped.
    *
    * @throws IllegalArgumentException
    *   if a marker is found and `markerLength` is not finite and positive.
    * @throws CvError.NativeCall
    *   if `solvePnP` fails natively for any marker (see [[Ar.estimatePose]]).
    */
  def arMarkers(
      intrinsics: Intrinsics,
      markerLength: Double,
      dictionary: ArucoDictionary = Aruco.DefaultDictionary
  ): Seq[MarkerPose] =
    Aruco
      .detect(img.mat, dictionary)
      .flatMap(m => Ar.estimatePose(m, markerLength, intrinsics).map(MarkerPose(m, _)))

  /** Draws a 3D coordinate frame at every marker's pose — the classic "is my pose right?" overlay. X is red,
    * Y green, Z blue (pointing out of the tag toward the camera). `markerLength` is the tag's real side; the
    * axes are drawn at `axisLength`, or at half the side when it is `None`. Markers the solver declines are
    * dropped. Consumes this image and returns the annotated one. A precondition or marker-detection failure
    * leaves the image with the caller; a failure while drawing releases it.
    *
    * @throws IllegalArgumentException
    *   if `axisLength` is not finite, or a marker is found and `markerLength` is not finite and positive.
    * @throws CvError.NativeCall
    *   if `solvePnP` fails natively for any marker (see [[Ar.estimatePose]]).
    */
  def drawMarkerAxes(
      intrinsics: Intrinsics,
      markerLength: Double,
      dictionary: ArucoDictionary = Aruco.DefaultDictionary,
      axisLength: Option[Double] = None
  ): Image =
    require(axisLength.forall(_.isFinite), s"axisLength must be finite, got $axisLength")
    val len = axisLength.getOrElse(markerLength / 2.0)
    val axes = Seq(Point3(0, 0, 0), Point3(len, 0, 0), Point3(0, len, 0), Point3(0, 0, len))
    Ar.drawProjected(img, intrinsics, markerLength, dictionary, axes): (m, pts) =>
      m.drawLine(pts(0), pts(1), Scalar.Red, internal.Overlay.Stroke) // X
      m.drawLine(pts(0), pts(2), Scalar.Green, internal.Overlay.Stroke) // Y
      m.drawLine(pts(0), pts(3), Scalar.Blue, internal.Overlay.Stroke) // Z

  /** Draws a wireframe cube standing on every marker, sized to the marker's side when `size` is `None` — the
    * "hello world" of marker AR. Consumes this image and returns the annotated one. Markers the solver
    * declines are dropped. A precondition or marker-detection failure leaves the image with the caller; a
    * failure while drawing releases it.
    *
    * @throws IllegalArgumentException
    *   if `size` is not finite, or a marker is found and `markerLength` is not finite and positive.
    * @throws CvError.NativeCall
    *   if `solvePnP` fails natively for any marker (see [[Ar.estimatePose]]).
    */
  def drawMarkerCube(
      intrinsics: Intrinsics,
      markerLength: Double,
      dictionary: ArucoDictionary = Aruco.DefaultDictionary,
      color: Scalar = Scalar.Green,
      size: Option[Double] = None
  ): Image =
    require(size.forall(_.isFinite), s"size must be finite, got $size")
    val cube = size.getOrElse(markerLength)
    Ar.drawProjected(img, intrinsics, markerLength, dictionary, Ar.cubeCorners(cube)): (m, pts) =>
      Ar.cubeEdges.foreach((a, b) => m.drawLine(pts(a), pts(b), color, internal.Overlay.Stroke))
