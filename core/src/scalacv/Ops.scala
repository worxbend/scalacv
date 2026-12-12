package scalacv

import org.opencv.calib3d.Calib3d
import org.opencv.core.{Core, CvType, Mat}
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo

/* Imgproc and Core operations as extension methods on `Mat`.
 *
 * Every op here follows the ownership contract published in the Scaladoc of `Mats`: it allocates a fresh,
 * caller-owned destination and never writes to, releases or aliases its receiver. The social-media effects
 * are in Effects.scala, the deskew pipeline in Deskew.scala and the `Mats` helpers in Mats.scala, all under
 * the same contract and the same `scalacv` package.
 */

/** OpenCV's per-axis anchor-at-kernel-centre sentinel. `inline` keeps it off the JVM-visible API surface. */
private inline def KernelCenterCoordinate: Int = -1

/** OpenCV's anchor-at-kernel-centre sentinel. `inline` keeps it off the JVM-visible API surface. */
private inline def KernelCenter: Point = Point(KernelCenterCoordinate, KernelCenterCoordinate)

/** The `Sobel` kernel size that selects the 3x3 Scharr kernel. `inline` keeps it off the JVM-visible API. */
private inline def ScharrKernel: Int = -1

/** The destination depth for the operators that can change it — the derivative operators, and [[normalize]].
  *
  * Worth a type of its own rather than a bare `int` because `OutputDepth.SameAsSource` is a trap on the
  * commonest input: `Sobel` on an 8-bit unsigned image with `ddepth = -1` clips every negative derivative to
  * zero, so half of each edge silently disappears. `OutputDepth.Signed16` then [[convertScaleAbs]] is the
  * standard fix.
  */
enum OutputDepth(val cvValue: Int):

  /** `ddepth = -1` — the destination gets the source's depth. */
  case SameAsSource extends OutputDepth(-1)
  case Unsigned8 extends OutputDepth(CvType.CV_8U)
  case Signed16 extends OutputDepth(CvType.CV_16S)
  case Float32 extends OutputDepth(CvType.CV_32F)
  case Float64 extends OutputDepth(CvType.CV_64F)

extension (self: Mat)

  /** Converts between colour spaces. The channel count of the result follows the conversion, not the source.
    */
  def cvtColor(conversion: ColorConversion): Managed[Mat] =
    Mats.produce("cvtColor")(Imgproc.cvtColor(self, _, conversion.cvValue))

  /** Gaussian blur.
    *
    * `kernel` may be `Size(0, 0)`, in which case OpenCV derives the kernel from the sigmas; otherwise both
    * extents must be positive and odd. A `sigmaY` of 0 means "same as `sigmaX`", which is OpenCV's own
    * default and not a degenerate value.
    *
    * `border` may not be `BorderType.Wrap` — see [[BorderType.requireFilterSupport]].
    *
    * @throws IllegalArgumentException
    *   if `kernel` is neither `Size(0, 0)` nor positive and odd in both extents, if `sigmaX` or `sigmaY` is
    *   not finite, if `kernel` is zero with no positive `sigmaX` to derive it from, or if `border` is
    *   `BorderType.Wrap`.
    */
  def gaussianBlur(
      kernel: Size,
      // 0 means "derive the deviation from the kernel size", which is OpenCV's own default and
      // the overwhelmingly common call. Requiring it explicitly made the commonest use of the
      // commonest filter needlessly verbose; the require below still rejects the one combination
      // that is meaningless, a zero kernel with no sigma to derive from.
      sigmaX: Double = 0,
      sigmaY: Double = 0,
      border: BorderType = BorderType.Reflect101
  ): Managed[Mat] =
    Preconditions.requireOddKernelOrSigmaDerived("gaussianBlur", kernel)
    require(
      sigmaX.isFinite && sigmaY.isFinite,
      s"gaussianBlur sigmas must be finite, got sigmaX=$sigmaX sigmaY=$sigmaY"
    )
    // `.toInt`, as `requireOddKernel` truncates: `Size(0.5, 0.5)` is positive as a Double and a 0x0 kernel
    // natively.
    require(
      sigmaX > 0 || kernel.width.toInt > 0,
      s"gaussianBlur needs either a positive sigmaX or a real kernel; got sigmaX=$sigmaX and $kernel"
    )
    BorderType.requireFilterSupport("gaussianBlur", border)
    Mats.produce("gaussianBlur"):
      Imgproc.GaussianBlur(self, _, kernel.toCv, sigmaX, sigmaY, border.cvValue)

  /** Normalised box filter. `anchor` defaults to `Point(-1, -1)`, OpenCV's spelling of "the kernel centre".
    *
    * Named `boxBlur`, not `blur`, on purpose: the high-level [[Image.blur]] is a radius-based *Gaussian*, and
    * a mid-level method sharing that name would silently switch filter families (and output hash) the moment
    * a caller drops from `image.blur(2)` to `image.mat.blur(...)`. The two are different algorithms; the
    * names say so.
    *
    * `border` may not be `BorderType.Wrap` — see [[BorderType.requireFilterSupport]].
    *
    * @throws IllegalArgumentException
    *   if `kernel` is not positive and odd in both extents, if `anchor` is not finite or, on either axis, is
    *   neither -1 nor inside the kernel, or if `border` is `BorderType.Wrap`.
    */
  def boxBlur(
      kernel: Size,
      anchor: Point = KernelCenter,
      border: BorderType = BorderType.Reflect101
  ): Managed[Mat] =
    Preconditions.requireOddKernel("boxBlur", kernel)
    // Per axis, as OpenCV's normalizeAnchor checks it, and on the int the JNI cast truncates each double to.
    def isAnchorCell(coordinate: Double, extent: Double): Boolean =
      val cell = coordinate.toInt
      cell == KernelCenterCoordinate || (cell >= 0 && cell < extent.toInt)
    require(
      anchor.isFinite && isAnchorCell(anchor.x, kernel.width) && isAnchorCell(anchor.y, kernel.height),
      s"boxBlur anchor must be -1 (the kernel centre) or inside the $kernel kernel on each axis, got $anchor"
    )
    BorderType.requireFilterSupport("boxBlur", border)
    Mats.produce("boxBlur")(Imgproc.blur(self, _, kernel.toCv, anchor.toCv, border.cvValue))

  /** Canny edge detection. The result is always `CV_8UC1` regardless of the source type.
    *
    * OpenCV accepts only 3, 5 and 7 for `apertureSize` — the Sobel aperture used internally — and aborts in
    * native code for anything else, so it is checked here instead.
    *
    * @throws IllegalArgumentException
    *   if `apertureSize` is not 3, 5 or 7.
    */
  def canny(
      threshold1: Double,
      threshold2: Double,
      apertureSize: Int = 3,
      l2Gradient: Boolean = false
  ): Managed[Mat] =
    require(
      threshold1.isFinite && threshold2.isFinite,
      s"canny thresholds must be finite, got threshold1=$threshold1 threshold2=$threshold2"
    )
    require(
      apertureSize == 3 || apertureSize == 5 || apertureSize == 7,
      s"canny apertureSize must be 3, 5 or 7, not $apertureSize"
    )
    Mats.produce("canny"):
      Imgproc.Canny(self, _, threshold1, threshold2, apertureSize, l2Gradient)

  /** Sobel derivative.
    *
    * See [[OutputDepth]] before leaving `depth` at its default on an 8-bit image. `border` may not be
    * `BorderType.Wrap` — see [[BorderType.requireFilterSupport]].
    *
    * @throws IllegalArgumentException
    *   if `dx` or `dy` is negative or both are zero, if `kernelSize` is neither -1 nor odd, positive and at
    *   most 31, if `kernelSize` is -1 (Scharr) and `dx + dy` is not 1, if `dx` or `dy` is not below
    *   `max(kernelSize, 3)`, or if `border` is `BorderType.Wrap`.
    */
  def sobel(
      dx: Int,
      dy: Int,
      kernelSize: Int = 3,
      depth: OutputDepth = OutputDepth.SameAsSource,
      scale: Double = 1,
      delta: Double = 0,
      border: BorderType = BorderType.Reflect101
  ): Managed[Mat] =
    require(
      scale.isFinite && delta.isFinite,
      s"sobel scale and delta must be finite, got scale=$scale delta=$delta"
    )
    require(dx >= 0 && dy >= 0 && (dx + dy) > 0, s"sobel needs a derivative order: dx=$dx dy=$dy")
    require(
      kernelSize == ScharrKernel || (kernelSize > 0 && kernelSize % 2 == 1),
      s"sobel kernelSize must be odd and positive, or -1 for the 3x3 Scharr kernel, not $kernelSize"
    )
    Preconditions.requireSobelAperture("sobel", kernelSize)
    if kernelSize == ScharrKernel then
      require(dx + dy == 1, s"sobel kernelSize=-1 (Scharr) needs dx + dy == 1: dx=$dx dy=$dy")
    else
      require(
        math.max(dx, dy) < math.max(kernelSize, 3),
        s"sobel derivative order must be below max(kernelSize, 3): dx=$dx dy=$dy kernelSize=$kernelSize"
      )
    BorderType.requireFilterSupport("sobel", border)
    Mats.produce("sobel"):
      Imgproc.Sobel(self, _, depth.cvValue, dx, dy, kernelSize, scale, delta, border.cvValue)

  /** Laplacian. `kernelSize` of 1 is the 3x3 aperture OpenCV special-cases, and is its default.
    *
    * `border` may not be `BorderType.Wrap` — see [[BorderType.requireFilterSupport]].
    *
    * @throws IllegalArgumentException
    *   if `kernelSize` is not odd, positive and at most 31, or if `border` is `BorderType.Wrap`.
    */
  def laplacian(
      kernelSize: Int = 1,
      depth: OutputDepth = OutputDepth.SameAsSource,
      scale: Double = 1,
      delta: Double = 0,
      border: BorderType = BorderType.Reflect101
  ): Managed[Mat] =
    require(
      scale.isFinite && delta.isFinite,
      s"laplacian scale and delta must be finite, got scale=$scale delta=$delta"
    )
    require(
      kernelSize > 0 && kernelSize % 2 == 1,
      s"laplacian kernelSize must be odd and positive, not $kernelSize"
    )
    Preconditions.requireSobelAperture("laplacian", kernelSize)
    BorderType.requireFilterSupport("laplacian", border)
    Mats.produce("laplacian"):
      Imgproc.Laplacian(self, _, depth.cvValue, kernelSize, scale, delta, border.cvValue)

  /** Histogram equalisation. OpenCV accepts `CV_8UC1` only; anything else fails in native code. */
  def equalizeHist(): Managed[Mat] =
    Mats.produce("equalizeHist")(Imgproc.equalizeHist(self, _))

  /** Thresholding.
    *
    * Returns a [[Thresholded]] — the thresholded image **and** the `double` OpenCV computed. Most wrappers
    * drop that number; for `Threshold.Auto.Otsu` and `Threshold.Auto.Triangle` it is the threshold OpenCV
    * chose, which is frequently the reason the call was made. For a fixed threshold it is just `value` handed
    * back. A named pair, not a tuple, so `.image` chains with [[pipe]] like every other op.
    *
    * `Imgproc.threshold` has a single 5-argument overload with no defaults, so every argument is spelled out
    * here rather than being layered over Java defaults that do not exist.
    */
  def threshold(
      value: Double,
      maxValue: Double = 255,
      kind: Threshold = Threshold.Binary
  ): Thresholded =
    require(
      value.isFinite && maxValue.isFinite,
      s"threshold value and maxValue must be finite, got value=$value maxValue=$maxValue"
    )
    val (out, computed) =
      Mats.produceWith("threshold")(dst => Imgproc.threshold(self, dst, value, maxValue, kind.cvValue))
    Thresholded(out, ThresholdResult(computed))

  /** Resizes to an absolute size, given here as a [[Size]] whose two `Double` extents are **truncated toward
    * zero** on the way into native code: `Size(1.9, 1.9)` asks for a 1×1 image.
    *
    * That truncation is why the check below is on the truncated integers and not on the doubles. A computed
    * target such as `Size(width * factor, height * factor)` with a small factor lands between 0 and 1, which
    * is positive as a `Double` but empty as a `cv::Size`, and OpenCV then aborts with
    * `CV_Assert(inv_scale_x > 0)` — a `CvError.NativeCall` quoting a C++ expression, in place of the
    * `IllegalArgumentException` naming the caller's own argument that this file promises for a zero target
    * size. Checking after truncation is what `Preconditions.requireOddKernel` already does for kernels.
    *
    * @throws IllegalArgumentException
    *   if `size` truncates to less than 1x1 pixel.
    */
  def resize(size: Size, interpolation: Interpolation = Interpolation.Linear): Managed[Mat] =
    Preconditions.requirePositiveRasterSize("resize", size, "target")
    Mats.produce("resize"):
      Imgproc.resize(self, _, size.toCv, 0, 0, interpolation.cvValue)

  /** Resizes by independent x and y scale factors. Rejects a pair of factors that would round this Mat's own
    * size down to an empty one.
    *
    * A separate method rather than an overload because OpenCV distinguishes the two modes by passing
    * `Size(0, 0)` — a sentinel that has no business in a typed API.
    *
    * Positive factors are not on their own enough to know the call is legal: OpenCV derives the destination
    * from the receiver as `cvRound(cols * fx)` × `cvRound(rows * fy)` and then asserts `!dsize.empty()`, so
    * shrinking a small image hard enough (a 100-pixel sprite at `fx = 0.005`) dies in native code. The check
    * therefore has to be against the receiver's extent, not against the factors.
    *
    * `math.rint` and not `.toInt` or `math.round`, because `cvRound` rounds half **to even**: on a 100-wide
    * source `fx = 0.006` legitimately yields a 1-pixel result that truncation would reject, and `fx = 0.025`
    * yields 2 where `math.round` says 3. Note the asymmetry with [[resize]], where the destination arrives as
    * a `cv::Size` and is truncated instead — the two native paths genuinely round differently, so one shared
    * rule would be wrong for one of them.
    *
    * @throws IllegalArgumentException
    *   if `fx` or `fy` is not finite and positive, or if they would scale this Mat to an empty size or beyond
    *   `Int.MaxValue` pixels in either extent.
    */
  def scaled(fx: Double, fy: Double, interpolation: Interpolation = Interpolation.Linear): Managed[Mat] =
    require(
      fx.isFinite && fy.isFinite && fx > 0 && fy > 0,
      s"scaled needs finite, positive factors, got fx=$fx fy=$fy"
    )
    val rw = math.rint(self.cols * fx)
    val rh = math.rint(self.rows * fy)
    require(
      rw <= Int.MaxValue && rh <= Int.MaxValue,
      s"scaled by fx=$fx fy=$fy turns ${self.cols}x${self.rows} into ${rw}x$rh, which exceeds Int.MaxValue"
    )
    val w = rw.toInt
    val h = rh.toInt
    require(
      w > 0 && h > 0,
      s"scaled by fx=$fx fy=$fy shrinks ${self.cols}x${self.rows} to ${w}x$h, which is empty"
    )
    Mats.produce("scaled"):
      Imgproc.resize(self, _, Size(0, 0).toCv, fx, fy, interpolation.cvValue)

  /** Scales, takes the absolute value, and saturating-casts to 8-bit unsigned.
    *
    * The companion to a `OutputDepth.Signed16` [[sobel]]: it is what turns a signed derivative back into
    * something displayable without losing the negative lobe.
    */
  def convertScaleAbs(alpha: Double = 1, beta: Double = 0): Managed[Mat] =
    require(
      alpha.isFinite && beta.isFinite,
      s"convertScaleAbs alpha and beta must be finite, got alpha=$alpha beta=$beta"
    )
    Mats.produce("convertScaleAbs")(Core.convertScaleAbs(self, _, alpha, beta))

  /** Weighted sum: `self * alpha + other * beta + gamma`.
    *
    * `other` is borrowed, exactly like the receiver — it is neither released nor aliased.
    */
  def addWeighted(alpha: Double, other: Mat, beta: Double, gamma: Double = 0): Managed[Mat] =
    require(
      alpha.isFinite && beta.isFinite && gamma.isFinite,
      s"addWeighted weights must be finite, got alpha=$alpha beta=$beta gamma=$gamma"
    )
    Mats.produce("addWeighted")(Core.addWeighted(self, alpha, other, beta, gamma, _))

  /** Median blur — each pixel becomes the median of its `ksize`×`ksize` neighbourhood. The standard cure for
    * salt-and-pepper noise, and unlike a Gaussian it does not smear edges. `ksize` must be odd and ≥ 3.
    *
    * @throws IllegalArgumentException
    *   if `ksize` is not odd and at least 3.
    */
  def medianBlur(ksize: Int): Managed[Mat] =
    require(ksize >= 3 && ksize % 2 == 1, s"medianBlur ksize must be odd and ≥ 3, got $ksize")
    Mats.produce("medianBlur")(Imgproc.medianBlur(self, _, ksize))

  /** Edge-preserving bilateral filter: smooths flat regions while keeping edges crisp. Markedly slower than a
    * Gaussian. `diameter` ≤ 0 lets OpenCV derive it from `sigmaSpace`.
    */
  def bilateralFilter(diameter: Int, sigmaColor: Double, sigmaSpace: Double): Managed[Mat] =
    require(
      sigmaColor.isFinite && sigmaSpace.isFinite,
      s"bilateralFilter sigmas must be finite, got sigmaColor=$sigmaColor sigmaSpace=$sigmaSpace"
    )
    Mats.produce("bilateralFilter")(Imgproc.bilateralFilter(self, _, diameter, sigmaColor, sigmaSpace))

  /** Adaptive threshold — a threshold computed per neighbourhood rather than once for the whole image, which
    * is what makes it hold up under uneven lighting (document scans, OCR pre-processing). `CV_8UC1` only.
    *
    * `mode` is restricted to `Threshold.Mode.Binary` / `Threshold.Mode.BinaryInv` because OpenCV's
    * `adaptiveThreshold` accepts exactly those two; it replaces the `inverse: Boolean` this parameter used to
    * be — a boolean trap at the call site (`inverse = true` says nothing about *what* is inverted) when
    * `Threshold.Mode` already models the distinction by name.
    *
    * @param blockSize
    *   the neighbourhood side; must be odd and ≥ 3.
    * @param c
    *   a constant subtracted from the local mean/Gaussian — raise it to keep less.
    *
    * @throws IllegalArgumentException
    *   if `blockSize` is not odd and at least 3, or if `mode` is not `Binary` or `BinaryInv`.
    */
  def adaptiveThreshold(
      maxValue: Double = 255,
      method: AdaptiveMethod = AdaptiveMethod.Gaussian,
      blockSize: Int = 11,
      c: Double = 2.0,
      mode: Threshold.Mode = Threshold.Mode.Binary
  ): Managed[Mat] =
    require(
      maxValue.isFinite && c.isFinite,
      s"adaptiveThreshold maxValue and c must be finite, got maxValue=$maxValue c=$c"
    )
    Preconditions.requireAdaptiveBlockSize(blockSize)
    require(
      mode == Threshold.Mode.Binary || mode == Threshold.Mode.BinaryInv,
      s"adaptiveThreshold accepts only Binary or BinaryInv, not $mode — OpenCV has no adaptive " +
        "Truncate/ToZero"
    )
    Mats.produce("adaptiveThreshold"):
      Imgproc.adaptiveThreshold(self, _, maxValue, method.cvValue, mode.cvValue, blockSize, c)

  /** Mirrors the image across an axis — see [[Flip]]. */
  def flip(flip: Flip): Managed[Mat] =
    Mats.produce("flip")(Core.flip(self, _, flip.cvValue))

  /** A lossless quarter-turn rotation — exact pixels, no interpolation. See [[Rotation]]. */
  def rotate(rotation: Rotation): Managed[Mat] =
    Mats.produce("rotate")(Core.rotate(self, _, rotation.cvValue))

  /** Rotates by an arbitrary angle (degrees, counter-clockwise) about the centre, **expanding the canvas so
    * no corner is clipped**. `scale` zooms at the same time. The exposed border is filled per `border`.
    *
    * The fill is named `color` here just as in [[border]], and the `Constant` default — where the filters
    * default to `BorderType.Reflect101` — is deliberate: a filter reflects so the kernel's support region
    * stays *inside* the image content, which avoids edge ringing; a geometric transform exposes pixels that
    * were never in the frame at all, and there a reflected or replicated edge would smear the image's own
    * content into the border. A constant outside colour (black, or white for a scanned page) reads as
    * background instead.
    *
    * @throws IllegalArgumentException
    *   if `degrees` is not finite, if `scale` is not finite and positive, or if the expanded canvas would be
    *   empty or wider or taller than `Int.MaxValue` pixels.
    */
  def rotated(
      degrees: Double,
      scale: Double = 1.0,
      interpolation: Interpolation = Interpolation.Linear,
      border: BorderType = BorderType.Constant,
      color: Scalar = Scalar.Black
  ): Managed[Mat] =
    require(degrees.isFinite, s"rotated degrees must be finite, got $degrees")
    require(scale.isFinite && scale > 0, s"rotated scale must be finite and positive, got $scale")
    warpAboutCenter(self, degrees, scale, Canvas.Expand, interpolation, border, color, "warpAffine")

  /** Removes lens distortion using calibrated camera [[Intrinsics]] — the barrel/pincushion bend a real lens
    * adds is mapped back out, so straight edges in the world come back straight. A no-op (a plain copy) when
    * `intrinsics.distortion` is empty. See `scalacv.vision.Calibration`.
    */
  def undistorted(intrinsics: Intrinsics): Managed[Mat] =
    Managed.scopeProducing: own =>
      val camera = own(intrinsics.cameraMatrix)
      val dist = own(intrinsics.distCoeffs)
      // The destination is deliberately NOT owned by the scope — it is what this method hands back.
      Mats.produce("undistort")(dst => Calib3d.undistort(self, dst, camera, dist))

  /** Adds a border (padding) of the given pixel widths on each side.
    *
    * @throws IllegalArgumentException
    *   if any border width is negative.
    */
  def border(
      top: Int,
      bottom: Int,
      left: Int,
      right: Int,
      borderType: BorderType = BorderType.Constant,
      color: Scalar = Scalar.Black
  ): Managed[Mat] =
    require(
      top >= 0 && bottom >= 0 && left >= 0 && right >= 0,
      s"border widths cannot be negative: top=$top bottom=$bottom left=$left right=$right"
    )
    Mats.produce("copyMakeBorder"):
      Core.copyMakeBorder(self, _, top, bottom, left, right, borderType.cvValue, color.toCv)

  /** Morphological erosion with a `radius`-derived structuring element — shrinks bright regions, removes
    * small bright specks. `iterations` applies it repeatedly.
    *
    * @throws IllegalArgumentException
    *   if `radius` or `iterations` is less than 1, or if `radius` is too large for a kernel side.
    */
  def erode(radius: Int = 1, shape: MorphShape = MorphShape.Rect, iterations: Int = 1): Managed[Mat] =
    withStructuringElement("erode", radius, shape, iterations): (kernel, iters) =>
      Mats.produce("erode")(Imgproc.erode(self, _, kernel, KernelCenter.toCv, iters))

  /** Morphological dilation — grows bright regions, fills small dark gaps.
    *
    * @throws IllegalArgumentException
    *   if `radius` or `iterations` is less than 1, or if `radius` is too large for a kernel side.
    */
  def dilate(radius: Int = 1, shape: MorphShape = MorphShape.Rect, iterations: Int = 1): Managed[Mat] =
    withStructuringElement("dilate", radius, shape, iterations): (kernel, iters) =>
      Mats.produce("dilate")(Imgproc.dilate(self, _, kernel, KernelCenter.toCv, iters))

  /** A compound morphological operation (open/close/gradient/top-hat/black-hat) — see [[MorphOp]].
    *
    * @throws IllegalArgumentException
    *   if `radius` or `iterations` is less than 1, or if `radius` is too large for a kernel side.
    */
  def morphology(
      op: MorphOp,
      radius: Int = 1,
      shape: MorphShape = MorphShape.Rect,
      iterations: Int = 1
  ): Managed[Mat] =
    withStructuringElement("morphologyEx", radius, shape, iterations): (kernel, iters) =>
      Mats.produce("morphologyEx"):
        Imgproc.morphologyEx(self, _, op.cvValue, kernel, KernelCenter.toCv, iters)

  /** Bitwise NOT — inverts every pixel (`255 - v` for 8-bit). */
  def bitwiseNot(): Managed[Mat] =
    Mats.produce("bitwiseNot")(Core.bitwise_not(self, _))

  /** Absolute per-element difference `|self - other|`. `other` is borrowed. The basis of frame-difference
    * motion detection — see `scalacv.vision.MotionDetector`.
    */
  def absdiff(other: Mat): Managed[Mat] =
    Mats.produce("absdiff")(Core.absdiff(self, other, _))

  /** A binary mask (`CV_8UC1`, 0 or 255) of the pixels whose every channel lies within `[lo, hi]`. The core
    * of colour segmentation — usually run on an HSV image. `lo` must not exceed `hi` in any channel; checked
    * here, per [[extractChannel]]'s index precheck, because OpenCV reports an inverted range only as an empty
    * mask — a plausible-looking result that is silently wrong.
    *
    * @throws IllegalArgumentException
    *   if `lo` exceeds `hi` in any channel.
    */
  def inRange(lo: Scalar, hi: Scalar): Managed[Mat] =
    require(
      lo.v0 <= hi.v0 && lo.v1 <= hi.v1 && lo.v2 <= hi.v2 && lo.v3 <= hi.v3,
      s"inRange needs lo <= hi channel by channel, got lo=$lo hi=$hi"
    )
    Mats.produce("inRange")(Core.inRange(self, lo.toCv, hi.toCv, _))

  /** Keeps this image only where `mask` (`CV_8UC1`) is non-zero; the rest becomes black. `mask` is borrowed.
    */
  def masked(mask: Mat): Managed[Mat] =
    Mats.produce("masked")(Core.bitwise_and(self, self, _, mask))

  /** Linearly rescales values into `[alpha, beta]` (min-max normalisation) and hands the result back at
    * `depth`. Useful for stretching contrast, and the standard way of bringing a non-8-bit result — a
    * disparity map, a distance transform, a float Sobel response — into a displayable range.
    *
    * `depth` defaults to `OutputDepth.Unsigned8` rather than to OpenCV's own `dtype = -1`, which means "same
    * depth as the source". With `-1` a `CV_32F` input rescaled to `[0, 255]` comes back as a `CV_32F` holding
    * the values 0..255, so the second half of the job — making it displayable — never happened:
    * [[Image.toBufferedImage]] rejects it, `applyColorMap` ([[colorMap]]) aborts in native code because it
    * takes `CV_8UC1`/`CV_8UC3` only, and `imwrite` only survives it by silently coercing behind our back. For
    * an already-8-bit source `Unsigned8` and `-1` are the same conversion, so a plain contrast stretch is
    * unaffected by the default.
    *
    * Pass `OutputDepth.SameAsSource` for a stretch that must keep the source's precision — rescaling a float
    * image into `[0, 1]` for a model's input, for instance, where 8-bit would collapse the range onto 256
    * levels.
    */
  def normalize(
      alpha: Double = 0,
      beta: Double = 255,
      depth: OutputDepth = OutputDepth.Unsigned8
  ): Managed[Mat] =
    require(
      alpha.isFinite && beta.isFinite,
      s"normalize alpha and beta must be finite, got alpha=$alpha beta=$beta"
    )
    Mats.produce("normalize")(Core.normalize(self, _, alpha, beta, Core.NORM_MINMAX, depth.cvValue))

  /** Extracts a single channel as its own image.
    *
    * @throws IllegalArgumentException
    *   if `index` is not a channel of this Mat.
    */
  def extractChannel(index: Int): Managed[Mat] =
    require(
      index >= 0 && index < self.channels,
      s"channel $index is out of range for a ${self.channels}-channel image"
    )
    Mats.produce("extractChannel")(Core.extractChannel(self, _, index))

  /** Unsharp-mask sharpening: adds back `amount` × (image − its blur). `amount` 0 is a no-op; ~1 is a firm
    * sharpen. Overdo it and haloes appear at edges.
    *
    * @throws IllegalArgumentException
    *   if `amount` is negative or not finite
    */
  def sharpen(amount: Double = 1.0): Managed[Mat] =
    require(amount.isFinite && amount >= 0, s"sharpen amount must be finite and non-negative, got $amount")
    gaussianBlur(Size(0, 0), sigmaX = 3.0).replacing(blurred => addWeighted(1 + amount, blurred, -amount))

  /** Applies a false-colour map — turns a single-channel image (a depth map, a motion field, any data) into a
    * colour heatmap. See [[Colormap]].
    */
  def colorMap(map: Colormap): Managed[Mat] =
    Mats.produce("applyColorMap")(Imgproc.applyColorMap(self, _, map.cvValue))

  /** Inpaints the region under `mask` (`CV_8UC1`, non-zero = repair) from its surroundings — remove a
    * scratch, an object, or a watermark. `mask` is borrowed.
    *
    * @throws IllegalArgumentException
    *   if `radius` is not finite and positive.
    */
  def inpaint(mask: Mat, radius: Double = 3.0): Managed[Mat] =
    require(radius.isFinite && radius > 0, s"inpaint radius must be finite and positive, got $radius")
    Mats.produce("inpaint")(Photo.inpaint(self, mask, _, radius, Photo.INPAINT_TELEA))

  /** Seamlessly clones this image (the foreground object) into `background` at `center`, blending gradients
    * so the paste is invisible (Poisson editing). `mask` (`CV_8UC1`) marks the object; `background` and
    * `mask` are borrowed. The result is `background`-sized.
    *
    * @throws IllegalArgumentException
    *   if `center` is not finite or exceeds `Int` range.
    */
  def seamlessCloneInto(background: Mat, mask: Mat, center: Point): Managed[Mat] =
    Preconditions.requireRasterPoint("seamlessCloneInto", "center", center)
    Mats.produce("seamlessClone")(
      Photo.seamlessClone(self, background, mask, center.toCv, _, Photo.NORMAL_CLONE)
    )

  /** Builds a `radius`-derived structuring element, runs `f` with it, and frees it — the one place morphology
    * allocates a kernel.
    */
  private def withStructuringElement(op: String, radius: Int, shape: MorphShape, iterations: Int)(
      f: (Mat, Int) => Managed[Mat]
  ): Managed[Mat] =
    require(radius >= 1, s"$op radius must be ≥ 1, got $radius")
    require(iterations >= 1, s"$op iterations must be ≥ 1, got $iterations")
    // `radius * 2 + 1` wraps negative past this bound and would be rejected as "a Size cannot be negative",
    // a message that names neither the radius nor the operation.
    val kernelSize = Preconditions.squareKernel(op, radius)
    val kernel = Cv.orThrow("getStructuringElement"):
      Imgproc.getStructuringElement(shape.cvValue, kernelSize.toCv)
    Managed(kernel).replacing(f(_, iterations))

extension (self: Managed[Mat])

  /** Hands the wrapped Mat to `f` and releases it once `f` has produced its own result.
    *
    * This is the whole reason the ownership contract in [[Mats]] is safe to write down. Each op returns a Mat
    * the caller owns, so a chain of them produces one owned Mat per stage, and every stage but the last is
    * garbage the moment the next one returns. `pipe` makes that the default rather than something the caller
    * has to remember: `self` is consumed, and using it afterwards throws `IllegalStateException` instead of
    * reading freed memory.
    *
    * {{{
    * val edges = src.gaussianBlur(Size(5, 5), 1.5).pipe(_.canny(50, 150))
    * }}}
    *
    * The release happens in a `finally`, so a stage that throws does not leak its input either. For a
    * terminal stage that produces something other than a Mat — a count, a `Seq[Rect]` — use `Managed.use`,
    * which has the same shape and the same guarantee.
    */
  def pipe(f: Mat => Managed[Mat]): Managed[Mat] =
    self.replacing(f)

/** How [[warpAboutCenter]] sizes its destination. */
private[scalacv] enum Canvas:

  /** Widen the destination to the rotated bounding box, so no corner is clipped. */
  case Expand

  /** Keep the source's frame size — a deskew must not resize the page it is correcting. */
  case KeepFrame

/** The one place a `getRotationMatrix2D` + `warpAffine` rotation about the image centre is assembled — shared
  * by [[rotated]] here and `deskew` in Deskew.scala, which differ only in [[Canvas]] policy.
  *
  * getRotationMatrix2D gives a 2x3 affine about the pixel-grid centre `((w - 1) / 2, (h - 1) / 2)` — not
  * `(w / 2, h / 2)`, which would shift an exact quarter turn by one pixel off the canvas and break its match
  * with the lossless `rotate(Rotation)`; with an expanded canvas the translation column is shifted so the
  * whole rotated image lands inside it. The rotation matrix is scoped by `Managed.replacing` and freed before
  * this returns; only the produced destination escapes.
  *
  * A plain function rather than an extension member because it never touches the receiver — the source Mat
  * arrives as `src` — and `private[scalacv]` rather than `private` so Deskew.scala can call it; the cohesion
  * call (recorded in Deskew.scala's header) is that one shared rotation beats two copies of the same geometry
  * drifting apart.
  */
private[scalacv] def warpAboutCenter(
    src: Mat,
    degrees: Double,
    scale: Double,
    expandCanvas: Boolean,
    interpolation: Interpolation,
    border: BorderType,
    color: Scalar,
    op: String
): Managed[Mat] =
  val canvas = if expandCanvas then Canvas.Expand else Canvas.KeepFrame
  warpAboutCenter(src, degrees, scale, canvas, interpolation, border, color, op)

private[scalacv] def warpAboutCenter(
    src: Mat,
    degrees: Double,
    scale: Double,
    canvas: Canvas,
    interpolation: Interpolation,
    border: BorderType,
    color: Scalar,
    op: String
): Managed[Mat] =
  val w = src.cols
  val h = src.rows
  val rotation = Cv.orThrow("getRotationMatrix2D")(
    Imgproc.getRotationMatrix2D(Point((w - 1) / 2.0, (h - 1) / 2.0).toCv, degrees, scale)
  )
  // Rejects a rotated bounding box that rounds to zero or overflows an Int: warpAffine reads a zero dsize as
  // "use the source size", so a vanishing scale would silently come back at the source's size, and an
  // oversized box would wrap negative when narrowed. An empty src is let through so warpAffine keeps
  // reporting it as the native failure it always was. A local def, not a file-private one, because a
  // top-level `private def` still compiles to a public bytecode method that the API golden would list.
  def expandedCanvas(m: Mat): (Int, Int) =
    val (cos, sin) = Cv.orThrow(op)((math.abs(m.get(0, 0)(0)), math.abs(m.get(0, 1)(0))))
    val outW = math.round(h * sin + w * cos)
    val outH = math.round(h * cos + w * sin)
    def fits(side: Long): Boolean = side >= 1 && side <= Int.MaxValue
    require(
      src.empty() || (fits(outW) && fits(outH)),
      s"$op by degrees=$degrees scale=$scale turns ${w}x$h into ${outW}x$outH, which is empty or too large"
    )
    (outW.toInt, outH.toInt)
  Managed(rotation).replacing: m =>
    val (newW, newH) = canvas match
      case Canvas.Expand => expandedCanvas(m)
      case Canvas.KeepFrame => (w, h)
    Cv.orThrow(op):
      m.put(0, 2, m.get(0, 2)(0) + (newW - w) / 2.0)
      m.put(1, 2, m.get(1, 2)(0) + (newH - h) / 2.0): Unit
    Mats.produce(op): dst =>
      Imgproc.warpAffine(
        src,
        dst,
        m,
        Size(newW.toDouble, newH.toDouble).toCv,
        interpolation.cvValue,
        border.cvValue,
        color.toCv
      )
