package scalacv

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
