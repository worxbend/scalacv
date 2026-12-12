package scalacv.vision

import java.util.ArrayList

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import org.opencv.calib3d.Calib3d
import org.opencv.core.{Mat, MatOfPoint2f, MatOfPoint3f, Point3, Size as CvSize, TermCriteria}
import org.opencv.imgproc.Imgproc

import scalacv.*

/** A planar chessboard calibration target, described by its **inner-corner** grid.
  *
  * The number that matters to OpenCV is the count of corners *between* squares, not the number of squares: a
  * board of 10×7 squares has a 9×6 inner grid, so that is what you pass here. `squareSize` is the real edge
  * length of one square, in whatever unit you want the calibration expressed in — millimetres and metres are
  * both common. It only scales the translation part of the recovered geometry; the intrinsics (`fx`, `fy`,
  * `cx`, `cy`) are in pixels regardless.
  *
  * @param columns
  *   inner corners across (squares-across − 1).
  * @param rows
  *   inner corners down (squares-down − 1).
  * @param squareSize
  *   the physical side length of one square.
  * @throws IllegalArgumentException
  *   if the inner grid is smaller than 2×2, or `squareSize` is not finite and positive.
  */
final case class ChessboardPattern(columns: Int, rows: Int, squareSize: Double = 1.0):
  require(columns >= 2 && rows >= 2, s"a chessboard needs at least a 2×2 inner grid, got $columns×$rows")
  require(squareSize.isFinite && squareSize > 0, s"squareSize must be finite and positive, got $squareSize")

  /** Total inner corners the detector should find — `columns × rows`. */
  def corners: Int = columns * rows

  private[vision] def patternSize: CvSize = CvSize(columns.toDouble, rows.toDouble)

  /** The inner corners as 3D model points on the `z = 0` plane, in `findChessboardCorners`' row-major order
    * and scaled by [[squareSize]]. Caller-owned; release it.
    */
  private[vision] def objectPoints: MatOfPoint3f =
    val pts =
      for
        r <- 0 until rows
        c <- 0 until columns
      yield Point3(c * squareSize, r * squareSize, 0.0)
    // Allocated empty and filled under a rollback: the varargs constructor allocates before it copies, so
    // a failed copy would strand the native Mat before the caller could own it.
    Mats.fillNative("Calibration.objectPoints")(MatOfPoint3f())(_.fromArray(pts*))

/** The result of a camera calibration: the recovered [[Intrinsics]], the image size they were measured at,
  * and the RMS reprojection error (in pixels) the solver achieved.
  *
  * The reprojection error is the headline quality number: it is the root-mean-square distance, over every
  * corner of every view, between where a corner actually sat and where the recovered model says it should be.
  * Under ~1px is a good calibration; several pixels means blurry captures, a bad board, or too few angles.
  *
  * The `intrinsics` are the same [[Intrinsics]] that [[Ar]], [[HeadPose]] and [[Localizer]] take — so a real
  * calibration drops straight into the pose stack in place of [[Intrinsics.approx]]'s field-of-view guess,
  * and an [[Image]] can be undistorted with [[Image.undistort]].
  * @throws IllegalArgumentException
  *   if `reprojectionError` is negative or non-finite.
  */
final case class Calibration(intrinsics: Intrinsics, imageSize: Size, reprojectionError: Double):
  require(
    reprojectionError.isFinite && reprojectionError >= 0,
    s"reprojectionError must be finite and non-negative, got $reprojectionError"
  )

/** Camera calibration from chessboard captures — the foundation the metric parts of the vision stack were
  * built to sit on.
  *
  * Everything that turns pixels into geometry ([[VisualOdometry]], [[Localizer]], [[Ar]], [[HeadPose]]) needs
  * to know the camera's focal length, optical centre and lens distortion. Without a calibration they run on
  * [[Intrinsics.approx]]'s 60° field-of-view guess (centred principal point, no distortion) — enough to *see*
  * an overlay track, not enough to *measure*. This turns the guess into measured numbers: show the camera a
  * chessboard from a handful of angles, and [[fromChessboard]] recovers the [[Intrinsics]].
  *
  * {{{
  * val board = ChessboardPattern(columns = 9, rows = 6, squareSize = 0.025) // 25 mm squares
  * val views = (1 to 15).flatMap(i => Image.read(s"calib/$i.jpg").toOption)
  * Calibration.fromChessboard(views, board) match
  *   case Right(calib) =>
  *     println(f"calibrated to ${calib.reprojectionError}%.3f px RMS")
  *     val straight = frame.undistort(calib)         // lens distortion removed
  *     Ar.estimatePose(marker, 0.05, calib.intrinsics) // metric marker pose
  *   case Left(err) => System.err.println(err.getMessage)
  * }}}
  */
object Calibration:

  /** `findChessboardCorners` flags: adaptive thresholding copes with uneven lighting, and normalising the
    * image gamma before the search makes it robust to exposure. The pair is OpenCV's own recommended default.
    */
  private val DetectFlags = Calib3d.CALIB_CB_ADAPTIVE_THRESH | Calib3d.CALIB_CB_NORMALIZE_IMAGE

  /** Sub-pixel refinement stops at 30 iterations or a 1e-3 px move, whichever comes first. */
  private val RefineCriteria = TermCriteria(TermCriteria.EPS + TermCriteria.COUNT, 30, 1e-3)

  /** cornerSubPix search half-window: 11 px half-size, a 23x23 window. */
  private val RefineHalfWindow = CvSize(11, 11)

  /** cornerSubPix dead zone: (-1, -1) disables it. */
  private val NoDeadZone = CvSize(-1, -1)

  /** Finds and sub-pixel-refines the inner-corner grid of `pattern` in `image`.
    *
    * `None` if the *whole* board is not visible — the detector is all-or-nothing, so a partially occluded or
    * cropped board finds nothing rather than a subset. The returned points are in image pixels, row-major
    * from the board's origin corner, and are plain immutable data safe to keep after `image` is freed.
    *
    * This returns `Option`, not `Either`, on purpose: "the board is not in this frame" is an ordinary query
    * result, not a failure — the same reason [[Tracker.update]] and the detectors return `Option`/`Seq`. It
    * is [[fromChessboard]], where too few boards or a non-converging solver *is* a failure, that returns
    * `Either[`[[CvError.CalibrationFailed]]`, _]`.
    *
    * @throws IllegalArgumentException
    *   if `image` has 2 channels (neither grey nor convertible to grey).
    * @throws CvError.NativeCall
    *   if the grey conversion of `image` fails natively.
    */
  def findCorners(image: Image, pattern: ChessboardPattern): Option[Seq[Point]] =
    detectIn(image.mat, pattern).map: corners =>
      Cleanup.releasingAfter(corners.release()):
        Cv.orThrow("Calibration.findCorners")(corners.toArray.map(Point.from).toSeq)

  /** Calibrates a pinhole camera from several `views` of the same chessboard `pattern`. The views are
    * **borrowed** (read only), not consumed — closing them stays the caller's job.
    *
    * Each view is searched for the board ([[findCorners]]); views where it is not fully visible are silently
    * skipped, so you can pass a whole capture folder and let the blurred or badly-angled frames drop out.
    * With at least `minViews` good views spanning a range of angles, `calibrateCamera` recovers the
    * intrinsics and lens distortion.
    *
    * `Left(`[[CvError.CalibrationFailed]]`)` if fewer than `minViews` views showed the whole board, or the
    * solver itself fails, or if the views do not all share one size (checked before any detection).
    *
    * @param minViews
    *   how many good views to require. Three is the practical floor; ten-plus from varied angles is where the
    *   numbers get trustworthy.
    * @throws IllegalArgumentException
    *   if `minViews` is below 1, or a view has 2 channels (neither grey nor convertible to grey).
    * @throws CvError.NativeCall
    *   if a view's grey conversion or the staging of the board's object points fails natively.
    */
  def fromChessboard(
      views: Seq[Image],
      pattern: ChessboardPattern,
      minViews: Int = 3
  ): Either[CvError, Calibration] =
    require(minViews >= 1, s"minViews must be positive, got $minViews")
    if views.isEmpty then Left(CvError.CalibrationFailed("no views were provided"))
    else
      val imageSize = views.head.size
      views.find(_.size != imageSize) match
        case Some(odd) =>
          Left(CvError.CalibrationFailed(s"all views must share one size; got $imageSize and ${odd.size}"))
        case None => calibrateViews(views, pattern, minViews, imageSize)

  /** Detects the board in each view and calibrates over the views that showed it. All views share
    * `imageSize`.
    */
  private def calibrateViews(
      views: Seq[Image],
      pattern: ChessboardPattern,
      minViews: Int,
      imageSize: Size
  ): Either[CvError, Calibration] =
    val imagePoints = mutable.ArrayBuffer.empty[MatOfPoint2f]
    Cleanup.releasingAfter(Cleanup.releaseAll(imagePoints)(_.release())):
      for view <- views do detectIn(view.mat, pattern).foreach(imagePoints += _)
      if imagePoints.size < minViews then
        Left(
          CvError.CalibrationFailed(
            s"need at least $minViews views showing the whole ${pattern.columns}×${pattern.rows} inner " +
              s"grid, but only ${imagePoints.size} of ${views.size} did"
          )
        )
      else calibrate(imagePoints.toSeq, pattern, imageSize)

  /** Runs `calibrateCamera` over the collected correspondences and reads the result back into a
    * [[Calibration]].
    *
    * A solver that throws is `CalibrationFailed`, not `NativeCall`: the scaladoc of [[fromChessboard]]
    * promises that case when "the solver itself fails", and a `calibrateCamera` assertion on degenerate views
    * is exactly that, not a programming error at a call site.
    */
  private def calibrate(
      imagePoints: Seq[MatOfPoint2f],
      pattern: ChessboardPattern,
      imageSize: Size
  ): Either[CvError, Calibration] =
    // OpenCV allocates the per-view rotation/translation Mats it puts in these lists, so they are the one
    // thing the scope below cannot own; they are freed afterwards whatever happens inside.
    val rvecs = ArrayList[Mat]()
    val tvecs = ArrayList[Mat]()
    Cleanup.releasingAfter(Cleanup.releaseAll(rvecs.asScala ++ tvecs.asScala)(_.release())):
      Managed.scope: own =>
        // Every view sees the same rigid board, so one object-point Mat is shared across all views (OpenCV
        // accepts the same Mat repeated) — owned once by the scope, so it is freed exactly once.
        val obj = own(pattern.objectPoints)
        val objectPoints = Seq.fill(imagePoints.size)(obj)
        val cameraMatrix = own(Mat())
        val distCoeffs = own(Mat())
        val solved = Cv.attempt("calibrateCamera"):
          Calib3d.calibrateCamera(
            objectPoints.map(m => m: Mat).asJava,
            imagePoints.map(m => m: Mat).asJava,
            imageSize.toCv,
            cameraMatrix,
            distCoeffs,
            rvecs,
            tvecs
          )
        solved match
          case Right(rms) => toCalibration(rms, cameraMatrix, distCoeffs, imageSize)
          case Left(CvError.NativeCall(_, cause)) =>
            Left(
              Causes.attaching(
                CvError.CalibrationFailed(s"calibrateCamera failed: ${Causes.describe(cause)}"),
                cause
              )
            )
          case Left(other) => Left(other)

  /** Turns the solver's raw output into a [[Calibration]], or `Left(CalibrationFailed)` where the numbers are
    * unusable: a non-finite or negative RMS, or a camera matrix the [[Intrinsics]] constructor refuses (a
    * non-positive focal length, a non-finite entry). Those are solver outcomes on degenerate input, and this
    * is reached from an `Either` method, so they must not surface as the constructors'
    * `IllegalArgumentException`. Package-visible so the degenerate cases, which no synthetic view set reaches
    * deterministically, can be tested directly.
    */
  private[scalacv] def toCalibration(
      rms: Double,
      camera: Mat,
      dist: Mat,
      imageSize: Size
  ): Either[CvError, Calibration] =
    if !(rms.isFinite && rms >= 0) then
      Left(CvError.CalibrationFailed(s"the solver returned a non-finite reprojection error ($rms)"))
    else
      try Right(Calibration(readIntrinsics(camera, dist), imageSize, rms))
      catch
        case e: IllegalArgumentException =>
          val detail = s"the solver produced an unusable camera model: ${Causes.describe(e)}"
          Left(Causes.attaching(CvError.CalibrationFailed(detail), e))

  /** Reads the 3×3 camera matrix and the `CV_64F` distortion row into an [[Intrinsics]]. */
  private def readIntrinsics(camera: Mat, dist: Mat): Intrinsics =
    val n = dist.total().toInt
    val d = Array.ofDim[Double](n)
    // reads the coeffs into `d`; the pixel count `get` returns is unused
    if n > 0 then
      val _ = dist.get(0, 0, d)
    Intrinsics(
      fx = camera.get(0, 0)(0),
      fy = camera.get(1, 1)(0),
      cx = camera.get(0, 2)(0),
      cy = camera.get(1, 2)(0),
      distortion = d.toSeq
    )

  /** [[detect]] on a borrowed grey view of `view`: `detect` only reads its input and returns a freshly
    * allocated corners Mat, so the grey view never needs an owned clone.
    */
  private def detectIn(view: Mat, pattern: ChessboardPattern): Option[MatOfPoint2f] =
    Mats.withGrayscale(view)(detect(_, pattern))

  /** Detects and refines the board in an already-grayscale Mat, returning the live corners Mat (caller frees)
    * or `None`. Kept separate from [[findCorners]] because [[fromChessboard]] needs the Mat, not a copy.
    */
  private def detect(gray: Mat, pattern: ChessboardPattern): Option[MatOfPoint2f] =
    Cv.attempt("findChessboardCorners")(MatOfPoint2f())
      .toOption
      .flatMap: corners =>
        // Cv.attempt folds only native failures; any other throw escaping it must not strand `corners`. Every
        // outcome but a refined board (a Right) frees `corners` here, in one place.
        Cleanup
          .releasingUnlessRight(corners.release()):
            // A view that makes OpenCV throw (a degenerate or oversized frame) is a view that yielded no usable
            // corners, not a reason to abort the whole multi-view calibration — fold the throw into `None`, the
            // same outcome as "no board found", and let `fromChessboard` decide if too few views survived.
            val found = Cv
              .attempt("findChessboardCorners")(
                Calib3d.findChessboardCorners(gray, pattern.patternSize, corners, DetectFlags)
              )
              .getOrElse(false)
            if !found then Left(())
            else
              Cv.attempt("cornerSubPix")(
                Imgproc.cornerSubPix(gray, corners, RefineHalfWindow, NoDeadZone, RefineCriteria)
              ).fold(_ => Left(()), _ => Right(corners))
          .toOption

/** Undistort an [[Image]] straight from a [[Calibration]] — unwraps its [[Intrinsics]] and delegates to
  * `Image.undistort(intrinsics)`. An extension method (in the vision layer) rather than a member of the core
  * `Image`, so the core need not depend on this camera-calibration type. `import scalacv.vision.*` gives
  * `frame.undistort(calib)`.
  */
extension (img: Image) def undistort(calibration: Calibration): Image = img.undistort(calibration.intrinsics)
