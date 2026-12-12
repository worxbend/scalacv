package scalacv

import scala.util.Using

import org.opencv.calib3d.Calib3d
import org.opencv.core as cv
import org.opencv.core.{Core, CvType, Mat}
import org.opencv.imgproc.Imgproc

import scalacv.Rejects.rejects
import scalacv.TestEither.{leftOrFail, orFail}
import scalacv.vision.*

/** Camera calibration from chessboard captures.
  *
  * The load-bearing test renders views of a board through a **known** pinhole camera and checks that
  * `fromChessboard` recovers it. A planar target seen by a real camera induces a homography per view (`H =
  * K·[r₁ r₂ t]`), so warping one flat board by those homographies produces physically consistent views —
  * exactly the input Zhang's method calibrates from — and the recovered `fx/fy/cx/cy` can be compared against
  * the ground truth that generated them. No camera, no fixture files: the pixels are synthesised.
  */
class CalibrationTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  // -- ground-truth camera & board -----------------------------------------------------------------

  private val fx = 800.0
  private val fy = 800.0
  private val imgW = 640
  private val imgH = 480
  private val cx = imgW / 2.0 // 320
  private val cy = imgH / 2.0 // 240

  private val board = ChessboardPattern(columns = 9, rows = 6) // 10×7 squares
  private val squarePx = 60 // pixels per square in the flat rendering
  private val marginPx = 60

  // -- a flat, front-on chessboard -----------------------------------------------------------------

  /** A crisp black-and-white chessboard with a white quiet zone, drawn directly into a Mat. */
  private def flatBoard(): Image =
    val squaresX = board.columns + 1
    val squaresY = board.rows + 1
    val w = squaresX * squarePx + 2 * marginPx
    val h = squaresY * squarePx + 2 * marginPx
    val m = Mat(h, w, CvType.CV_8UC3, cv.Scalar(255, 255, 255))
    Cleanup.releasingOnFailure(m.release()):
      for
        r <- 0 until squaresY
        c <- 0 until squaresX
        if (r + c) % 2 == 0
      do
        val roi = m.submat(
          marginPx + r * squarePx,
          marginPx + (r + 1) * squarePx,
          marginPx + c * squarePx,
          marginPx + (c + 1) * squarePx
        )
        try
          Mats.fill(roi, cv.Scalar(0, 0, 0))
        finally roi.release()
      Image.wrap(Managed(m))

  /** Maps board-square coordinates `(X, Y)` to flat-image pixels: `p = margin + (X+1)·squarePx`. The `+1`
    * accounts for the flat board's first square, so the first inner corner lands at `margin + squarePx`.
    */
  private def flatToWorld: Mat =
    // p_flat = A · [X, Y, 1];  A = [[S, 0, m+S], [0, S, m+S], [0, 0, 1]]
    val a = Mat(3, 3, CvType.CV_64F, cv.Scalar(0))
    Cleanup.releasingOnFailure(a.release()):
      a.put(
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
      )
      a

  private def kMatrix: Mat =
    val k = Mat(3, 3, CvType.CV_64F, cv.Scalar(0))
    Cleanup.releasingOnFailure(k.release()):
      k.put(0, 0, fx, 0.0, cx, 0.0, fy, cy, 0.0, 0.0, 1.0)
      k

  /** `a·b` into a Mat the scope owns, along with gemm's unused `src3` operand. */
  private def matMul(own: Managed.Scope)(a: Mat, b: Mat): Mat =
    val dst = own(Mat())
    Core.gemm(a, b, 1.0, own(Mat()), 0.0, dst)
    dst

  /** Renders the flat board as this camera would see it from orientation `(rxDeg, ryDeg)`, placed so the
    * whole board fits the frame. Returns a `640×480` view.
    */
  private def renderView(flat: Image, rxDeg: Double, ryDeg: Double): Image =
    val dst = Managed(Mat())
    Cleanup.releasingOnFailure(dst.release()):
      Managed.scope: own =>
        val h = viewHomography(own)(rxDeg, ryDeg)
        Imgproc.warpPerspective(
          flat.mat,
          dst.get,
          h,
          cv.Size(imgW.toDouble, imgH.toDouble),
          Imgproc.INTER_LINEAR,
          Core.BORDER_CONSTANT,
          cv.Scalar(255, 255, 255)
        )
      Image.wrap(dst)

  /** The flat-pixels → view-pixels homography for orientation `(rxDeg, ryDeg)`, owned by `own`. */
  private def viewHomography(own: Managed.Scope)(rxDeg: Double, ryDeg: Double): Mat =
    val rvec = own(Mat(3, 1, CvType.CV_64F))
    rvec.put(0, 0, math.toRadians(rxDeg), math.toRadians(ryDeg), 0.0)
    val rot = own(Mat())
    Calib3d.Rodrigues(rvec, rot)
    // Centre the board (world centre ≈ (5, 3.5)) in front of the camera, deep enough that a tilt keeps the
    // whole board — plus its white quiet zone — inside the frame.
    val t = Array(-5.0, -3.5, 18.0)
    // M = [r1 | r2 | t] — the plane-to-camera map for z = 0 points.
    val model = own(Mat(3, 3, CvType.CV_64F))
    for i <- 0 until 3 do
      model.put(i, 0, rot.get(i, 0)(0))
      model.put(i, 1, rot.get(i, 1)(0))
      model.put(i, 2, t(i))
    val hCam = matMul(own)(own(kMatrix), model) // flatWorld-coords → view pixels
    val aInv = own(Mat())
    Core.invert(own(flatToWorld), aInv)
    matMul(own)(hCam, aInv) // flat pixels → view pixels

  /** One rendered view per orientation; a failure part-way releases the views already rendered. */
  private def views(): Seq[Image] =
    Using.resource(flatBoard()): flat =>
      val built = Vector.newBuilder[Image]
      Cleanup.releasingOnFailure(Cleanup.releaseAll(built.result())(_.close())):
        for (rx, ry) <- viewOrientations do built += renderView(flat, rx, ry)
        built.result()

  private val viewOrientations: Seq[(Double, Double)] =
    Seq((0.0, 0.0), (14.0, 0.0), (-14.0, 0.0), (0.0, 14.0), (0.0, -14.0), (10.0, 10.0), (-10.0, -10.0))

  // -- tests ---------------------------------------------------------------------------------------

  test("findCorners locates the full inner grid on a flat board"):
    val flat = flatBoard()
    try
      val corners = Calibration.findCorners(flat, board)
      assert(corners.isDefined, "the whole board is visible; corners should be found")
      assertEquals(corners.get.size, board.corners) // 9 × 6 = 54
      // Every corner must sit inside the image.
      assert(corners.get.forall(p => p.x >= 0 && p.y >= 0 && p.x < flat.width && p.y < flat.height))
    finally flat.close()

  test("findCorners returns None when the board is absent"):
    val blank = Image.blank(320, 240, Scalar.White)
    try assertEquals(Calibration.findCorners(blank, board), None)
    finally blank.close()

  test("fromChessboard recovers the camera that rendered the views"):
    val vs = views()
    try
      val calib = Calibration.fromChessboard(vs, board, minViews = 5).orFail
      assertEquals(calib.imageSize, Size(imgW.toDouble, imgH.toDouble))
      val i = calib.intrinsics
      // The reprojection error is dominated by corner-rasterisation, not model mismatch: sub-pixel.
      assert(
        calib.reprojectionError < 1.0,
        s"RMS reprojection error too high: ${calib.reprojectionError}"
      )
      // Recovered focal length and principal point track the ground truth (fx=fy=800, cx=320, cy=240).
      assert(math.abs(i.fx - fx) / fx < 0.15, s"fx off: got ${i.fx}, expected $fx")
      assert(math.abs(i.fy - fy) / fy < 0.15, s"fy off: got ${i.fy}, expected $fy")
      assert(math.abs(i.cx - cx) < 40, s"cx off: got ${i.cx}, expected $cx")
      assert(math.abs(i.cy - cy) < 40, s"cy off: got ${i.cy}, expected $cy")
    finally Cleanup.releaseAll(vs)(_.close())

  test("fromChessboard fails cleanly when too few views show the board"):
    Using.Manager { use =>
      val flat = use(flatBoard())
      val blank = use(Image.blank(imgW, imgH, Scalar.White))
      // One good view, one blank — below the default minViews.
      Calibration.fromChessboard(Seq(flat, blank), board).leftOrFail match
        case _: CvError.CalibrationFailed => ()
        case other => fail(s"expected CalibrationFailed, got $other", other)
      // Empty input is also a clean Left, not a throw.
      Calibration.fromChessboard(Seq.empty, board).leftOrFail match
        case _: CvError.CalibrationFailed => ()
        case other => fail(s"expected CalibrationFailed, got $other", other)
    }.get

  test("fromChessboard rejects views of mixed sizes before detecting anything"):
    Using.Manager { use =>
      val flat = use(flatBoard())
      val smaller = use(Image.blank(flat.width / 2, flat.height / 2, Scalar.White))
      Calibration.fromChessboard(Seq(flat, smaller), board, minViews = 1).leftOrFail match
        case e: CvError.CalibrationFailed => assert(e.getMessage.contains("one size"), e.getMessage)
        case other => fail(s"expected CalibrationFailed, got $other", other)
    }.get

  test("a non-finite reprojection error is CalibrationFailed, not a throw"):
    // `calibrateCamera` on degenerate views can hand back a NaN RMS; `Calibration` would reject it with an
    // IllegalArgumentException, which must not escape an `Either` method.
    Managed.scope: own =>
      val camera = own(kMatrix)
      val dist = own(Mat())
      Calibration.toCalibration(Double.NaN, camera, dist, Size(imgW.toDouble, imgH.toDouble)).leftOrFail match
        case e: CvError.CalibrationFailed => assert(e.getMessage.contains("NaN"), e.getMessage)
        case other => fail(s"expected CalibrationFailed, got $other", other)

  test("a non-positive focal length from the solver is CalibrationFailed"):
    Managed.scope: own =>
      val camera = own(kMatrix)
      camera.put(0, 0, 0.0) // fx = 0: `Intrinsics` refuses it, and that refusal must become a Left
      val dist = own(Mat())
      Calibration.toCalibration(0.3, camera, dist, Size(imgW.toDouble, imgH.toDouble)).leftOrFail match
        case e: CvError.CalibrationFailed =>
          assert(e.getMessage.contains("unusable camera model"), e.getMessage)
          assert(
            e.getSuppressed.exists(_.isInstanceOf[IllegalArgumentException]),
            "the constructor's refusal must stay attached to the Left"
          )
        case other => fail(s"expected CalibrationFailed, got $other", other)

  test("undistort of a distortion-free calibration is a size-preserving pass-through"):
    val calib = Calibration(Intrinsics(fx, fy, cx, cy), Size(imgW.toDouble, imgH.toDouble), 0.2)
    scala.util.Using.Manager { use =>
      val ref = use(Image.blank(imgW, imgH, Scalar(30, 60, 90)))
      val out = use(ref.copy.undistort(calib))
      assertEquals(out.width, imgW)
      assertEquals(out.height, imgH)
      assertEqualsDouble(org.opencv.core.Core.norm(out.mat, ref.mat, org.opencv.core.Core.NORM_INF), 0.0, 0.0)
    }.get

  test("undistort with real distortion coefficients runs and preserves size"):
    val i = Intrinsics(fx, fy, cx, cy, distortion = Seq(-0.25, 0.08, 0.0, 0.0, 0.0))
    val calib = Calibration(i, Size(imgW.toDouble, imgH.toDouble), 0.3)
    scala.util.Using.Manager { use =>
      val ref = use(flatBoard().resizeTo(Size(imgW.toDouble, imgH.toDouble)))
      val out = use(ref.copy.undistort(calib))
      assertEquals(Size(out.width.toDouble, out.height.toDouble), Size(imgW.toDouble, imgH.toDouble))
      assert(org.opencv.core.Core.norm(out.mat, ref.mat, org.opencv.core.Core.NORM_INF) > 0.0)
    }.get

  test("ChessboardPattern rejects a degenerate grid or non-positive square"):
    rejects("at least a 2×2 inner grid, got 1×6")(ChessboardPattern(1, 6))
    rejects("squareSize must be finite and positive, got 0.0")(ChessboardPattern(9, 6, squareSize = 0))
    assertEquals(ChessboardPattern(9, 6).corners, 54)
