package scalacv

import org.opencv.core.{Core, CvType, Mat}
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo

/* The social-media effects: tone, stylisation and look-altering filters as extension methods on `Mat`.
 *
 * These follow the ownership contract documented on `Mats` to the letter — every op allocates a fresh
 * destination, never writes to or releases its receiver, and hands back a `Managed[Mat]` the caller owns.
 * Most of them share one input contract, the 8-bit 3-channel image, enforced up front by
 * [[Preconditions.require8Bit3Channel]] so a grey or float input fails as a named programmer error rather
 * than as a `CvError.NativeCall` from inside `org.opencv.photo`.
 */

/** Row-major BGR-to-BGR colour matrix for [[sepia]]. `inline` keeps these constants off the JVM-visible API.
  */
private inline def SepiaMatrix: Seq[Double] =
  Seq(0.131, 0.534, 0.272, 0.168, 0.686, 0.349, 0.189, 0.769, 0.393)

/** Fraction of the red and blue channels that a full `temperature` shift moves. */
private inline val TemperatureGain = 0.3

/** One lookup-table entry per 8-bit value. */
private inline val LutEntries = 256

/** The two outputs of `Mat.pencilSketchBoth`: the `colour` sketch (3-channel) and the `grey` one
  * (single-channel). A named pair rather than a tuple for the same reason [[Thresholded]] is one — the field
  * names, not positions, say which plate is which. Both Mats are owned by the receiver of the pair and must
  * be released independently.
  */
final case class PencilSketchPair(colour: Managed[Mat], grey: Managed[Mat]) extends AutoCloseable:

  /** The colour sketch under the preferred spelling; `colour` is kept for compatibility. The same handle, not
    * a copy: releasing either releases both.
    */
  def color: Managed[Mat] = colour

  /** Releases both plates, grey first, then colour. Idempotent, like [[Managed.release]]. A throwing grey
    * release still releases colour, and the highest-ranked failure is rethrown.
    */
  def close(): Unit = Cleanup.releaseAll(Seq(grey, colour))(_.release())

extension (self: Mat)

  /** Stylisation — a smooth, painterly cartoon look via edge-aware smoothing. Needs 8-bit 3-channel input.
    *
    * @throws IllegalArgumentException
    *   if `strength` or `detail` is not finite, or if the receiver is not an 8-bit 3-channel (`CV_8UC3`)
    *   image.
    */
  def stylize(strength: Float = 60, detail: Float = 0.45f): Managed[Mat] =
    require(
      strength.isFinite && detail.isFinite,
      s"stylize strength and detail must be finite, got strength=$strength detail=$detail"
    )
    Preconditions.require8Bit3Channel("stylize", self)
    Mats.produce("stylization")(Photo.stylization(self, _, strength, detail))

  /** A colour pencil-sketch rendering. Needs 8-bit 3-channel input. The greyscale sketch OpenCV also computes
    * is discarded — see [[pencilSketchBoth]] if you want it.
    *
    * @throws IllegalArgumentException
    *   if `strength`, `detail` or `shade` is not finite, or if the receiver is not an 8-bit 3-channel
    *   (`CV_8UC3`) image.
    */
  def pencilSketch(strength: Float = 60, detail: Float = 0.07f, shade: Float = 0.02f): Managed[Mat] =
    val both = pencilSketchBoth(strength, detail, shade)
    // Grey is dropped before the colour plate is returned. A throwing grey release must still free colour,
    // or that plate is neither returned nor released.
    Cleanup.releasingOnFailure(both.colour.release()):
      both.grey.release()
      both.colour

  /** Both halves of a pencil sketch: the colour rendering **and** the greyscale one OpenCV computes on the
    * way — the colour plate and the grey plate of the same drawing. [[pencilSketch]] pays for the grey output
    * and throws it away (the native call always fills both destinations); this overload exists for callers
    * that want the grey sketch too, so the work is never wasted. Needs 8-bit 3-channel input.
    *
    * Both Mats in the returned pair are owned by the caller and must be released independently.
    *
    * @throws IllegalArgumentException
    *   if `strength`, `detail` or `shade` is not finite, or if the receiver is not an 8-bit 3-channel
    *   (`CV_8UC3`) image.
    */
  def pencilSketchBoth(
      strength: Float = 60,
      detail: Float = 0.07f,
      shade: Float = 0.02f
  ): PencilSketchPair =
    require(
      strength.isFinite && detail.isFinite && shade.isFinite,
      s"pencilSketchBoth strength, detail and shade must be finite, " +
        s"got strength=$strength detail=$detail shade=$shade"
    )
    Preconditions.require8Bit3Channel("pencilSketchBoth", self)
    // Not `Mats.produce` — there are two destinations here, so the ownership contract (release everything
    // on failure) is spelled out with two nested guards. Colour is allocated inside grey's guard, so a
    // throwing constructor still frees grey, and the fill is inside colour's guard as well, so a failed fill
    // frees both — colour first, then grey.
    val grey = Mat()
    Cleanup.releasingOnFailure(grey.release()):
      val colour = Mat()
      Cleanup.releasingOnFailure(colour.release()):
        Cv.orThrow("pencilSketch")(Photo.pencilSketch(self, grey, colour, strength, detail, shade))
        PencilSketchPair(Managed(colour), Managed(grey))

  /** Detail enhancement — boosts local contrast and texture. Needs 8-bit 3-channel input.
    *
    * @throws IllegalArgumentException
    *   if `strength` or `detail` is not finite, or if the receiver is not an 8-bit 3-channel (`CV_8UC3`)
    *   image.
    */
  def detailEnhance(strength: Float = 10, detail: Float = 0.15f): Managed[Mat] =
    require(
      strength.isFinite && detail.isFinite,
      s"detailEnhance strength and detail must be finite, got strength=$strength detail=$detail"
    )
    Preconditions.require8Bit3Channel("detailEnhance", self)
    Mats.produce("detailEnhance")(Photo.detailEnhance(self, _, strength, detail))

  /** Edge-preserving smoothing — flattens texture while keeping edges (the basis of the painterly filters).
    * Needs 8-bit 3-channel input.
    *
    * @throws IllegalArgumentException
    *   if `strength` or `detail` is not finite, or if the receiver is not an 8-bit 3-channel (`CV_8UC3`)
    *   image.
    */
  def edgePreserving(strength: Float = 60, detail: Float = 0.4f): Managed[Mat] =
    require(
      strength.isFinite && detail.isFinite,
      s"edgePreserving strength and detail must be finite, got strength=$strength detail=$detail"
    )
    Preconditions.require8Bit3Channel("edgePreserving", self)
    Mats.produce("edgePreservingFilter")(
      Photo.edgePreservingFilter(self, _, Photo.RECURS_FILTER, strength, detail)
    )

  /** Sepia tone, via a colour matrix. Needs 8-bit 3-channel input.
    *
    * @throws IllegalArgumentException
    *   if the receiver is not an 8-bit 3-channel (`CV_8UC3`) image.
    */
  def sepia: Managed[Mat] =
    Preconditions.require8Bit3Channel("sepia", self)
    colorTransform("sepia", SepiaMatrix*)

  /** Gamma correction: `g` < 1 darkens the mid-tones, `g` > 1 lifts them. Needs 8-bit 3-channel input — the
    * same contract as its stylisation neighbours, enforced up front rather than as a `CvError.NativeCall`
    * from `Core.LUT` on a float image.
    *
    * @throws IllegalArgumentException
    *   if `g` is not a finite positive number, or the receiver is not an 8-bit 3-channel (`CV_8UC3`) image.
    */
  def gamma(g: Double): Managed[Mat] =
    require(g.isFinite && g > 0, s"gamma must be positive, got $g")
    Preconditions.require8Bit3Channel("gamma", self)
    lut(Array.tabulate(LutEntries)(i => math.round(math.pow(i / 255.0, 1.0 / g) * 255).toInt.min(255).max(0)))

  /** Posterises to `levels` tones per channel. Needs 8-bit input; other depths fail as
    * [[CvError.NativeCall]].
    *
    * @throws IllegalArgumentException
    *   if `levels` is outside `[2, 256]`.
    */
  def posterize(levels: Int): Managed[Mat] =
    require(levels >= 2 && levels <= 256, s"levels must be in [2, 256], got $levels")
    val step = 255.0 / (levels - 1)
    lut(Array.tabulate(LutEntries)(i => (math.round(i / step) * step).round.toInt.min(255)))

  /** Emboss, via a directional convolution. */
  def emboss: Managed[Mat] =
    withConstant("emboss", 3, 3, CvType.CV_32F)(
      _.put(0, 0, -2.0, -1.0, 0.0, -1.0, 1.0, 1.0, 0.0, 1.0, 2.0): Unit
    ): (k, dst) =>
      Imgproc.filter2D(self, dst, OutputDepth.SameAsSource.cvValue, k)

  /** Adjusts saturation: `factor` > 1 is more vivid, `< 1` toward grey, `0` fully grey (still 3-channel).
    * Needs 8-bit 3-channel input.
    *
    * @throws IllegalArgumentException
    *   if `factor` is negative or not finite, or the receiver is not an 8-bit 3-channel (`CV_8UC3`) image.
    */
  def saturate(factor: Double): Managed[Mat] =
    require(factor.isFinite && factor >= 0, s"saturation factor must be finite and non-negative, got $factor")
    Preconditions.require8Bit3Channel("saturate", self)
    self
      .cvtColor(ColorConversion.BgrToGray)
      .pipe(_.cvtColor(ColorConversion.GrayToBgr))
      .replacing(grey => self.addWeighted(factor, grey, 1 - factor))

  /** Colour temperature: `shift` > 0 warms (more red), `< 0` cools (more blue), in `[-1, 1]`. Needs 8-bit
    * 3-channel input.
    *
    * @throws IllegalArgumentException
    *   if `shift` is outside `[-1, 1]`, or the receiver is not an 8-bit 3-channel (`CV_8UC3`) image.
    */
  def temperature(shift: Double): Managed[Mat] =
    require(shift >= -1 && shift <= 1, s"temperature shift must be in [-1, 1], got $shift")
    Preconditions.require8Bit3Channel("temperature", self)
    colorTransform(
      "temperature",
      1 - TemperatureGain * shift,
      0.0,
      0.0,
      0.0,
      1.0,
      0.0,
      0.0,
      0.0,
      1 + TemperatureGain * shift
    )

  /** Applies a 3x3 colour matrix, given row-major as `coefficients`, through `Core.transform`. */
  private def colorTransform(op: String, coefficients: Double*): Managed[Mat] =
    withConstant(op, 3, 3, CvType.CV_32F)(_.put(0, 0, coefficients*): Unit)((m, dst) =>
      Core.transform(self, dst, m)
    )

  /** A 256-entry lookup table applied to every channel — the engine behind [[gamma]] and [[posterize]]. */
  private def lut(table: Array[Int]): Managed[Mat] =
    withConstant("LUT", 1, LutEntries, CvType.CV_8UC1)(_.put(0, 0, table.map(_.toByte)): Unit):
      (lookup, dst) => Core.LUT(self, lookup, dst)

/** Stages a small constant `rows`×`cols` Mat (a kernel, a colour matrix, a lookup table), writes it with
  * `fill`, then runs `run(constant, dst)` into a fresh owned destination. The constant is released whether
  * `fill` or `run` succeeds or throws, and `operation` names both the allocation and the native call.
  */
private def withConstant(operation: String, rows: Int, cols: Int, cvType: Int)(fill: Mat => Unit)(
    run: (Mat, Mat) => Unit
): Managed[Mat] =
  Managed(Mats.fillNative(operation)(Mat(rows, cols, cvType))(fill))
    .replacing(constant => Mats.produce(operation)(run(constant, _)))
