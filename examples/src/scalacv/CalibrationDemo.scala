package scalacv

import scala.util.Using

import org.opencv.calib3d.Calib3d
import org.opencv.core as cv
import org.opencv.core.{Core, CvType, Mat}
import org.opencv.imgproc.Imgproc

import scalacv.vision.*

/** Camera calibration, headless.
  *
  * A real calibration reads a chessboard from a camera at several angles; here the views are synthesised so
  * the demo runs with no hardware and no fixture files. A flat board is projected through a **known** pinhole
  * camera (`fx = fy = 800`, centre `320, 240`) tilted a few ways — the same physically consistent input a
  * real capture gives — and [[Calibration.fromChessboard]] recovers that camera back. The recovered
  * [[Intrinsics]] are exactly what [[Ar]], [[HeadPose]] and [[Localizer]] take, and what [[Image.undistort]]
  * uses.
  *
  * Reading a real capture from disk instead — the scope owns every view it reads, and the first unreadable
  * file, a failed calibration or a failed write all come back as the `Left`:
  * {{{
  * Managed.scope { own =>
  *   val reads = (1 to 15).map(i => Image.read(s"calib/$i.jpg").map(own(_)))
  *   reads
  *     .collectFirst { case Left(err) => err }
  *     .toLeft(reads.collect { case Right(view) => view })
  *     .flatMap(views => Calibration.fromChessboard(views, board))
  *     .flatMap(calib => Image.reading("wide.jpg")(_.undistort(calib).write("straight.jpg")).flatten)
  * } match
  *   case Right(()) => println("wrote straight.jpg")
  *   case Left(err) => println(s"calibration failed: ${err.getMessage}")
  * }}}
  */
@main def calibrationDemo(): Unit =
  import CalibrationScene.*
  OpenCv.load()

  // One scope owns the helper matrices and every view the moment each exists, so a throwing projection or
  // calibration frees all of them, not only on the happy path.
  Managed.scope: own =>
    val k = own(Mat(3, 3, CvType.CV_64F, cv.Scalar(0)))
    val aFlat = own(Mat(3, 3, CvType.CV_64F, cv.Scalar(0)))
    val aInv = own(Mat())
    fillCameraMatrix(k)
    fillBoardToImage(aFlat)
    Core.invert(aFlat, aInv)

    val views = Using.resource(flatBoard()): flat =>
      Calibration.findCorners(flat, board) match
        case Some(corners) =>
          println(s"found ${corners.size} of ${board.corners} inner corners on the flat board")
        case None => println("no board found (unexpected)")
      tilts.map(t => own(warpView(flat, k, aInv, t)))
    report(Calibration.fromChessboard(views, board, minViews = 4), views.head)

  println("OK")

/** The synthetic scene behind [[calibrationDemo]]: the board, the known camera and the views it produces. */
private object CalibrationScene:
  val board = ChessboardPattern(columns = 9, rows = 6, squareSize = 0.025) // 25 mm squares
  val viewWidthPx = 640
  val viewHeightPx = 480
  val fx = 800.0
  val fy = fx // square pixels
  val cx = viewWidthPx / 2.0
  val cy = viewHeightPx / 2.0
  val squarePx = 60
  val marginPx = 60
  val tilts = Seq((0.0, 0.0), (14.0, 0.0), (-14.0, 0.0), (0.0, 14.0), (0.0, -14.0), (10.0, 10.0))

  /** A crisp flat board with a white quiet zone. */
  def flatBoard(): Image =
    val w = (board.columns + 1) * squarePx + 2 * marginPx
    val h = (board.rows + 1) * squarePx + 2 * marginPx
    Image.wrap(Fixtures.drawn(rows = h, cols = w, CvType.CV_8UC3, cv.Scalar(255, 255, 255)): m =>
      for
        r <- 0 until board.rows + 1
        c <- 0 until board.columns + 1
        if (r + c) % 2 == 0
      do
        // A submat is a view onto `m`'s pixels, but it is still a native header of its own to free — and
        // `Managed.use` frees it even if the fill throws, which a bare `release()` after the call does not.
        val cell = m.submat(
          marginPx + r * squarePx,
          marginPx + (r + 1) * squarePx,
          marginPx + c * squarePx,
          marginPx + (c + 1) * squarePx
        )
        Managed.use(cell)(Mats.fill(_, cv.Scalar(0, 0, 0))))

  /** Writes the known pinhole camera matrix into the 3x3 `k`. */
  def fillCameraMatrix(k: Mat): Unit =
    k.put(0, 0, fx, 0.0, cx, 0.0, fy, cy, 0.0, 0.0, 1.0): Unit

  /** Writes the flat board's board-to-image homography (square size and margin) into the 3x3 `aFlat`. */
  def fillBoardToImage(aFlat: Mat): Unit =
    aFlat.put(
      0,
      0,
      squarePx.toDouble,
      0.0,
      (marginPx + squarePx).toDouble,
      0.0,
      squarePx.toDouble,
      (marginPx + squarePx).toDouble,
      0.0,
      0.0,
      1.0
    ): Unit

  /** Projects the flat board through camera `k`, tilted by `tilt` = (rx, ry) degrees. `aInv` maps image to
    * board.
    */
  def warpView(flat: Image, k: Mat, aInv: Mat, tilt: (Double, Double)): Image =
    val view = Managed.scopeProducing: own =>
      val h = tiltHomography(own, k, aInv, tilt)
      // The warped view escapes to the caller, so the scope must not own it: `Mats.produce` allocates, fills
      // under the Cv guard and releases on the exception path, and `scopeProducing` releases it too if
      // releasing the working matrices throws.
      Mats.produce("warpPerspective"): dst =>
        Imgproc.warpPerspective(
          flat.mat,
          dst,
          h,
          cv.Size(viewWidthPx.toDouble, viewHeightPx.toDouble),
          Imgproc.INTER_LINEAR,
          Core.BORDER_CONSTANT,
          cv.Scalar(255, 255, 255)
        )
    Image.wrap(view)

  /** The image-to-view homography `k * [r1 r2 t] * aInv` for a board tilted by `tilt` = (rx, ry) degrees.
    * Every working matrix, the returned one included, is owned by `own`.
    */
  private def tiltHomography(own: Managed.Scope, k: Mat, aInv: Mat, tilt: (Double, Double)): Mat =
    val (rx, ry) = tilt
    def matMul(a: Mat, b: Mat): Mat =
      val dst = own(Mat())
      // gemm computes alpha*A*B + beta*C. beta is 0, so C contributes nothing — but the signature still
      // requires a Mat, and that Mat still has to be freed.
      Core.gemm(a, b, 1.0, own(Mat()), 0.0, dst)
      dst

    val rvec = own(Mat(3, 1, CvType.CV_64F))
    rvec.put(0, 0, math.toRadians(rx), math.toRadians(ry), 0.0)
    val rot = own(Mat())
    Calib3d.Rodrigues(rvec, rot)
    // 18 squares out, shifted so every inner corner stays inside the 640x480 view at each tilt (the board
    // is not exactly centred).
    val t = Array(-5.0, -3.5, 18.0)
    // Model = [r1 r2 t]: the first two rotation columns beside the translation, read and written in one
    // native call each rather than one JNI round-trip per element.
    val r = new Array[Double](9)
    rot.get(0, 0, r): Unit
    val model = own(Mat(3, 3, CvType.CV_64F))
    model.put(0, 0, r(0), r(1), t(0), r(3), r(4), t(1), r(6), r(7), t(2)): Unit
    matMul(matMul(k, model), aInv)

  /** Prints the recovered camera against the ground truth and undistorts `sample` with it. */
  def report(result: Either[CvError, Calibration], sample: Image): Unit =
    result match
      case Right(calib) =>
        val i = calib.intrinsics
        println(f"recovered:  fx=${i.fx}%.1f  fy=${i.fy}%.1f  centre=(${i.cx}%.1f, ${i.cy}%.1f)")
        println(f"ground truth: fx=$fx%.1f  fy=$fy%.1f  centre=($cx%.1f, $cy%.1f)")
        println(f"RMS reprojection error: ${calib.reprojectionError}%.4f px")
        // Undistort the sample with the recovered model — a no-op here (synthetic lens is ideal), but this
        // is exactly the call that straightens a real wide-angle frame.
        sample
          .undistort(calib)
          .bytes(".png")
          .map(b => println(s"undistorted a frame: ${b.length} bytes"))
          .getOrThrow
      case Left(err) => println(s"calibration failed: ${err.getMessage}")
