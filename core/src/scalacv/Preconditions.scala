package scalacv

import java.nio.file.{FileSystems, Path}

import org.opencv.core.{CvType, Mat}

/** The Mat preconditions the mid-level ops share, in one place.
  *
  * Three call sites had each grown their own spelling of the same checks — the draw primitives in
  * `Draw.scala`, the Hough transforms in `Hough.scala`, and `findContours` in `Contours.scala` — and the
  * spellings had drifted: the draw side said "needs an image with data" while the contour side said "needs a
  * non-empty image" for what is the identical defect. Drift in precondition messages is not a cosmetic issue:
  * these are the errors a caller greps for, so one defect gets one message.
  *
  * The checks stay as `require` — a precondition failure is a programmer error under the error policy in
  * [[Cv]], throwing `IllegalArgumentException` rather than yielding a [[CvError]]. OpenCV's own checks for
  * these live in native code and abort with a `CvException` quoting a C++ expression that names neither the
  * call nor the real reason; failing here names the operation first and reports the actual type via
  * [[CvType.typeToString]], the same style the call sites used before the convergence.
  */
private[scalacv] object Preconditions:

  /** The largest radius whose odd kernel side `radius * 2 + 1` still fits an `Int`. */
  private val MaxKernelRadius: Int = (Int.MaxValue - 1) / 2

  /** The largest Sobel aperture OpenCV builds; `getSobelKernels` asserts `ksize <= 31` in native code, and
    * `Laplacian` builds its larger apertures from the same kernels.
    */
  private val MaxSobelKernel: Int = 31

  /** `op` needs a `radius` whose kernel side `radius * 2 + 1` does not wrap negative. `name` is the parameter
    * as the caller spelled it, so the message names what they actually passed.
    */
  def requireKernelRadius(op: String, radius: Int, name: String = "radius"): Unit =
    require(radius <= MaxKernelRadius, s"$op $name $radius is too large")

  /** The odd kernel side `radius * 2 + 1`, after [[requireKernelRadius]] has checked it cannot wrap. Lower
    * bounds stay with the caller: they differ per operation (a blur allows 0, morphology needs 1).
    */
  def kernelSide(op: String, radius: Int, name: String = "radius"): Int =
    requireKernelRadius(op, radius, name)
    radius * 2 + 1

  /** The square kernel [[Size]] whose side is [[kernelSide]] of `radius`, with the same check and message. */
  def squareKernel(op: String, radius: Int, name: String = "radius"): Size =
    val side = kernelSide(op, radius, name).toDouble
    Size(side, side)

  /** `op` needs a Sobel aperture OpenCV can build: at most [[MaxSobelKernel]]. */
  def requireSobelAperture(op: String, kernelSize: Int): Unit =
    require(kernelSize <= MaxSobelKernel, s"$op kernelSize must be at most $MaxSobelKernel, not $kernelSize")

  /** `adaptiveThreshold` needs an odd neighbourhood of at least 3 pixels. Shared so a pipeline that ends in
    * one (`forOcr`) can check it before it spends its input, with the identical message.
    */
  def requireAdaptiveBlockSize(blockSize: Int): Unit =
    require(
      blockSize >= 3 && blockSize % 2 == 1,
      s"adaptiveThreshold blockSize must be odd and ≥ 3, got $blockSize"
    )

  /** `op` needs an odd, positive kernel in both extents. OpenCV's own check lives in native code and aborts
    * with a `CvException` quoting a C++ expression; failing here names the parameter the caller actually
    * passed. Extents are truncated to `Int` first, as the JNI cast does.
    */
  def requireOddKernel(op: String, kernel: Size): Unit =
    requireOddKernelWithHint(op, kernel, hint = "")

  /** [[requireOddKernel]], except that exactly `Size(0, 0)` is also accepted: OpenCV then derives the kernel
    * from sigma. The message says so.
    */
  def requireOddKernelOrSigmaDerived(op: String, kernel: Size): Unit =
    if kernel.width.toInt != 0 || kernel.height.toInt != 0 then
      requireOddKernelWithHint(op, kernel, hint = " (or Size(0, 0) to derive it from sigma)")

  private def requireOddKernelWithHint(op: String, kernel: Size, hint: String): Unit =
    require(
      kernel.width <= Int.MaxValue && kernel.height <= Int.MaxValue,
      s"$op needs a kernel within Int.MaxValue pixels$hint, got $kernel"
    )
    val w = kernel.width.toInt
    val h = kernel.height.toInt
    require(
      w > 0 && h > 0 && w % 2 == 1 && h % 2 == 1,
      s"$op needs an odd, positive kernel$hint, got $kernel"
    )

  /** The 8-bit 3-channel (`CV_8UC3`) input contract of the photo/stylisation and tone ops, as a named
    * precondition. Without it a grey or float input reaches the native call and dies as
    * [[CvError.NativeCall]] — an unchecked, data-looking failure for what is really a programmer error,
    * exactly the split the ops' scaladoc promises to enforce with `IllegalArgumentException`.
    */
  def require8Bit3Channel(op: String, mat: Mat): Unit =
    require(
      mat.`type`() == CvType.CV_8UC3,
      s"$op needs an 8-bit 3-channel image (CV_8UC3), got ${mat.channels()} channel(s), " +
        s"depth ${mat.depth()}"
    )

  /** `op` needs a Mat with data behind it.
    *
    * Drawing into or searching a Mat with no allocated buffer throws from native code with a message that
    * names neither the call nor the reason, so the emptiness check is made here where the operation's name is
    * still known.
    */
  def requireNonEmpty(op: String, mat: Mat): Unit =
    require(!mat.empty(), s"$op needs a non-empty image; this Mat has no data")

  /** `op` needs a binary image: single-channel 8-bit, `CV_8UC1`.
    *
    * This is the input contract of anything that consumes an edge map or a threshold result — the Hough
    * transforms assert `CV_8UC1` in native code, and `findContours` is meant for the same shape of image.
    * Checking it here turns a JNI-side abort into an ordinary precondition failure that names the offending
    * type, per the error policy in [[Cv]].
    */
  def requireGray8(op: String, mat: Mat): Unit =
    require(
      !mat.empty() && mat.`type`() == CvType.CV_8UC1,
      s"$op needs a non-empty 8-bit single-channel image (typically the output of Canny), " +
        s"but got ${mat.cols()}x${mat.rows()} of type ${CvType.typeToString(mat.`type`())}"
    )

  /** `op` needs `rect` to have positive width and height and lie inside `mat`.
    *
    * The sums widen to `Long` before the comparison: a `Rect` admits `Int.MaxValue` extents, and `x + width`
    * as an `Int` wraps negative, passes a naive `<= cols` check, and hands an out-of-range ROI to `submat`,
    * where the only thing left to fail is the JVM itself (a `SIGSEGV` in `Mat.clone`).
    */
  def requireInside(op: String, rect: Rect, mat: Mat): Unit =
    require(rect.width > 0 && rect.height > 0, s"$op $rect must have positive width and height")
    require(
      rect.x >= 0 && rect.y >= 0 &&
        rect.x.toLong + rect.width <= mat.cols && rect.y.toLong + rect.height <= mat.rows,
      s"$op $rect does not fit inside ${mat.cols}x${mat.rows}"
    )

  /** Whether native code can take `p` without its `int` cast wrapping a coordinate. NaN and the infinities
    * are out of range too, so a `false` covers every coordinate the JNI cast would mangle.
    */
  def inRasterRange(p: Point): Boolean =
    p.isFinite && p.x >= Int.MinValue && p.x <= Int.MaxValue && p.y >= Int.MinValue && p.y <= Int.MaxValue

  /** `op` needs its point `name` to survive the JNI `int` cast: finite, and within `Int` range. */
  def requireRasterPoint(op: String, name: String, p: Point): Unit =
    require(inRasterRange(p), s"$op: $name must be finite and within Int range, got $p")

  /** `op` needs every point of `points` to survive the JNI `int` cast; see [[requireRasterPoint]]. */
  def requireRasterPoints(op: String, points: Seq[Point]): Unit =
    val firstBad = points.indexWhere(p => !inRasterRange(p))
    if firstBad >= 0 then requireRasterPoint(op, s"points($firstBad)", points(firstBad))

  private def inFloatRange(v: Double): Boolean =
    v.isFinite && v >= -Float.MaxValue && v <= Float.MaxValue

  /** Whether native code can take `p` as single-precision `float` without narrowing to `±Infinity`. NaN and
    * the infinities are out of range too, so a `false` covers every coordinate the JNI `float` cast would
    * turn into a non-finite value.
    */
  def inFloatRange(p: Point): Boolean =
    inFloatRange(p.x) && inFloatRange(p.y)

  /** Whether native code can take `p` as single-precision `float` without narrowing to `±Infinity`, across
    * all three coordinates.
    */
  def inFloatRange(p: Point3): Boolean =
    inFloatRange(p.x) && inFloatRange(p.y) && inFloatRange(p.z)

  private def floatRangeMessage(op: String, name: String, point: Point | Point3): String =
    s"$op: $name must be finite and within Float range, got $point"

  private def requireAllFloat[A <: Point | Point3](
      op: String,
      points: Seq[A],
      inRange: A => Boolean
  ): Unit =
    val firstBad = points.indexWhere(p => !inRange(p))
    if firstBad >= 0 then
      val bad = points(firstBad)
      require(inRange(bad), floatRangeMessage(op, s"points($firstBad)", bad))

  /** `op` needs its point `name` to survive the JNI `float` cast: finite, and within `Float` range. */
  def requireFloatPoint(op: String, name: String, p: Point): Unit =
    require(inFloatRange(p), floatRangeMessage(op, name, p))

  /** `op` needs every point of `points` to survive the JNI `float` cast; see [[requireFloatPoint]]. */
  def requireFloatPoints(op: String, points: Seq[Point]): Unit =
    requireAllFloat(op, points, inFloatRange)

  /** `op` needs every 3D point of `points` to survive the JNI `float` cast: finite, and within `Float` range.
    */
  def requireFloatPoint3s(op: String, points: Seq[Point3]): Unit =
    requireAllFloat(op, points, inFloatRange)

  /** `op` needs `rect`'s far edge, `x + width` and `y + height`, to survive the JNI `int` math: OpenCV
    * computes it as an `int`, so a sum past `Int.MaxValue` wraps negative and draws somewhere else. The sums
    * widen to `Long` before the comparison for the same reason as in [[requireInside]].
    */
  def requireRasterRect(op: String, rect: Rect): Unit =
    require(
      rect.x.toLong + rect.width <= Int.MaxValue && rect.y.toLong + rect.height <= Int.MaxValue,
      s"$op $rect: far edge exceeds Int range"
    )

  /** The channel counts an 8-bit image can be built, encoded or shown with: grey, BGR and BGRA. */
  private val ImageChannelCounts: Set[Int] = Set(1, 3, 4)

  /** Whether `n` is one of the image channel counts (1, 3 or 4) that blank, encode and AWT interop accept. */
  def isImageChannelCount(n: Int): Boolean = ImageChannelCounts.contains(n)

  /** `op` needs a finite, non-negative text `scale`; native code would otherwise render garbage or inverted
    * glyphs.
    */
  def requireFiniteScale(op: String, scale: Double): Unit =
    require(scale.isFinite && scale >= 0, s"$op: scale must be finite and non-negative, got $scale")

  /** `gaussianBlur` needs an odd or sigma-derived kernel, finite sigmas, either a positive `sigmaX` or a
    * non-zero kernel, and a filter-supported border mode.
    */
  def requireGaussianBlur(
      kernel: Size,
      sigmaX: Double,
      sigmaY: Double,
      border: BorderType = BorderType.Reflect101
  ): Unit =
    val op = "gaussianBlur"
    requireOddKernelOrSigmaDerived(op, kernel)
    require(
      sigmaX.isFinite && sigmaY.isFinite,
      s"$op sigmas must be finite, got sigmaX=$sigmaX sigmaY=$sigmaY"
    )
    // `.toInt`, as `requireOddKernel` truncates: `Size(0.5, 0.5)` is positive as a Double and a 0x0 kernel
    // natively.
    require(
      sigmaX > 0 || kernel.width.toInt > 0,
      s"$op needs either a positive sigmaX or a real kernel; got sigmaX=$sigmaX and $kernel"
    )
    BorderType.requireFilterSupport(op, border)

  /** `canny` needs finite thresholds and a Sobel aperture size of 3, 5 or 7. */
  def requireCanny(threshold1: Double, threshold2: Double, apertureSize: Int): Unit =
    require(
      threshold1.isFinite && threshold2.isFinite,
      s"canny thresholds must be finite, got threshold1=$threshold1 threshold2=$threshold2"
    )
    require(
      apertureSize == 3 || apertureSize == 5 || apertureSize == 7,
      s"canny apertureSize must be 3, 5 or 7, not $apertureSize"
    )

  /** `threshold` needs finite `value` and `maxValue`. */
  def requireThreshold(value: Double, maxValue: Double): Unit =
    require(
      value.isFinite && maxValue.isFinite,
      s"threshold value and maxValue must be finite, got value=$value maxValue=$maxValue"
    )

  /** `rotated` needs finite `degrees` and a finite, positive `scale`. */
  def requireRotated(degrees: Double, scale: Double = 1.0): Unit =
    require(degrees.isFinite, s"rotated degrees must be finite, got $degrees")
    require(scale.isFinite && scale > 0, s"rotated scale must be finite and positive, got $scale")

  /** `border` / `pad` widths cannot be negative. */
  def requireBorderWidths(top: Int, bottom: Int, left: Int, right: Int): Unit =
    require(
      top >= 0 && bottom >= 0 && left >= 0 && right >= 0,
      s"border widths cannot be negative: top=$top bottom=$bottom left=$left right=$right"
    )

  /** `bilateralFilter` needs finite `sigmaColor` and `sigmaSpace`. */
  def requireBilateralFilter(sigmaColor: Double, sigmaSpace: Double): Unit =
    require(
      sigmaColor.isFinite && sigmaSpace.isFinite,
      s"bilateralFilter sigmas must be finite, got sigmaColor=$sigmaColor sigmaSpace=$sigmaSpace"
    )

  /** `adaptiveThreshold` needs finite `maxValue` and `c`, an odd `blockSize >= 3`, and `Binary` or
    * `BinaryInv` mode.
    */
  def requireAdaptiveThreshold(
      maxValue: Double,
      blockSize: Int,
      c: Double,
      mode: Threshold.Mode
  ): Unit =
    require(
      maxValue.isFinite && c.isFinite,
      s"adaptiveThreshold maxValue and c must be finite, got maxValue=$maxValue c=$c"
    )
    requireAdaptiveBlockSize(blockSize)
    require(
      mode == Threshold.Mode.Binary || mode == Threshold.Mode.BinaryInv,
      s"adaptiveThreshold accepts only Binary or BinaryInv, not $mode — OpenCV has no adaptive " +
        "Truncate/ToZero"
    )

  /** Morphological ops (`erode`, `dilate`, `morphologyEx`) need `radius >= 1`, `iterations >= 1`, and a
    * radius whose kernel side does not wrap negative.
    */
  def requireMorphology(op: String, radius: Int, iterations: Int = 1): Unit =
    require(radius >= 1, s"$op radius must be ≥ 1, got $radius")
    require(iterations >= 1, s"$op iterations must be ≥ 1, got $iterations")
    requireKernelRadius(op, radius)

  /** `sharpen` needs a finite, non-negative `amount`. */
  def requireSharpenAmount(amount: Double): Unit =
    require(amount.isFinite && amount >= 0, s"sharpen amount must be finite and non-negative, got $amount")

  /** `normalize` needs finite `alpha` and `beta` bounds. */
  def requireNormalizeBounds(alpha: Double, beta: Double): Unit =
    require(
      alpha.isFinite && beta.isFinite,
      s"normalize alpha and beta must be finite, got alpha=$alpha beta=$beta"
    )

  /** `inpaint` needs a finite, positive `radius`. */
  def requireInpaintRadius(radius: Double): Unit =
    require(radius.isFinite && radius > 0, s"inpaint radius must be finite and positive, got $radius")

  /** `inRange` needs `lo <= hi` channel by channel. */
  def requireInRangeBounds(lo: Scalar, hi: Scalar): Unit =
    require(
      lo.v0 <= hi.v0 && lo.v1 <= hi.v1 && lo.v2 <= hi.v2 && lo.v3 <= hi.v3,
      s"inRange needs lo <= hi channel by channel, got lo=$lo hi=$hi"
    )

  /** Photo-module effects (`stylize`, `detailEnhance`, `edgePreserving`) need finite `strength` and `detail`.
    */
  def requireFiniteEffectParams(op: String, strength: Float, detail: Float): Unit =
    require(
      strength.isFinite && detail.isFinite,
      s"$op strength and detail must be finite, got strength=$strength detail=$detail"
    )

  /** `pencilSketchBoth` / `sketch` needs finite `strength`, `detail` and `shade`. */
  def requirePencilSketchParams(strength: Float, detail: Float, shade: Float): Unit =
    require(
      strength.isFinite && detail.isFinite && shade.isFinite,
      s"pencilSketchBoth strength, detail and shade must be finite, " +
        s"got strength=$strength detail=$detail shade=$shade"
    )

  /** `gamma` needs a finite, positive exponent `g`. */
  def requireGamma(g: Double): Unit =
    require(g.isFinite && g > 0, s"gamma must be positive, got $g")

  /** `posterize` needs `levels` in `[2, 256]`. */
  def requirePosterizeLevels(levels: Int): Unit =
    require(levels >= 2 && levels <= 256, s"levels must be in [2, 256], got $levels")

  /** `saturate` needs a finite, non-negative `factor`. */
  def requireSaturationFactor(factor: Double): Unit =
    require(factor.isFinite && factor >= 0, s"saturation factor must be finite and non-negative, got $factor")

  /** `temperature` needs `shift` in `[-1, 1]`. */
  def requireTemperatureShift(shift: Double): Unit =
    require(shift >= -1 && shift <= 1, s"temperature shift must be in [-1, 1], got $shift")

  /** `deskew` needs `maxAngle` in `(0, 90]`. */
  def requireDeskewMaxAngle(maxAngle: Double): Unit =
    require(maxAngle > 0 && maxAngle <= 90, s"maxAngle must be in (0, 90], got $maxAngle")

  /** `drawCircle` needs a non-negative `radius` and a raster-range `center`. */
  def requireDrawCircle(center: Point, radius: Int): Unit =
    require(radius >= 0, s"a circle cannot have a negative radius, got $radius")
    requireRasterPoint("drawCircle", "center", center)

  /** `drawText` needs a raster-range `at` point and a finite, non-negative `scale`. */
  def requireDrawText(at: Point, scale: Double): Unit =
    requireRasterPoint("drawText", "at", at)
    requireFiniteScale("drawText", scale)

  /** `drawContours` needs every contour point to survive the JNI `int` cast. */
  def requireDrawContours(contours: Seq[Contour]): Unit =
    contours.foreach(c => requireRasterPoints("drawContours", c.points))

  /** `drawRects` / `drawRectsInto` needs every rectangle's far edge to stay within `Int` range. */
  def requireDrawRects(rects: Seq[Rect]): Unit =
    rects.foreach(requireRasterRect("drawRect", _))

  private val Vowels: Set[Char] = Set('a', 'e', 'i', 'o', 'u')

  /** `op` needs `size` (`what`) to stay within `Int.MaxValue` and truncate to at least 1×1 whole pixels,
    * matching the `int` cast OpenCV performs across the JNI boundary.
    */
  def requirePositiveRasterSize(op: String, size: Size, what: String = "size"): Unit =
    require(
      size.width <= Int.MaxValue && size.height <= Int.MaxValue,
      s"$op $what exceeds Int.MaxValue pixels, got $size"
    )
    val w = size.width.toInt
    val h = size.height.toInt
    val article = if what.headOption.exists(c => Vowels.contains(c.toLower)) then "an" else "a"
    require(
      w > 0 && h > 0,
      s"$op needs $article $what of at least 1x1 pixel (at least one whole pixel per side), " +
        s"got ${w}x$h after truncation from $size"
    )

  /** Returns `Right(path.toString)` when `path` belongs to the default filesystem, or a descriptive `Left`
    * naming the non-default provider scheme so native `String`-path APIs fail closed before crossing JNI.
    */
  def defaultFileSystemPath(path: Path): Either[String, String] =
    val fs = path.getFileSystem
    if fs == FileSystems.getDefault then Right(path.toString)
    else
      val scheme = fs.provider().getScheme()
      Left(s"OpenCV requires a path on the default filesystem, got '$scheme' filesystem")
