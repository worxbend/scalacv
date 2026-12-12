package scalacv.graphs

import scalacv.*

/** A colour with an alpha channel — the palette for [[Picture]] graphics.
  *
  * Doodle-inspired: colours are values you build and transform (`.lighten`, `.fadeOut`, `.blend`) rather than
  * raw BGR triples. Stored as RGBA in `[0, 255]`; the renderer converts to OpenCV's BGR at the boundary, and
  * `alpha` drives per-shape transparency when a picture is drawn over an image.
  *
  * @throws IllegalArgumentException
  *   if a channel is outside `[0, 255]`.
  */
final case class Color(red: Int, green: Int, blue: Int, alpha: Int = 255):
  require(
    Color.isChannelValue(red) && Color.isChannelValue(green) && Color.isChannelValue(blue) &&
      Color.isChannelValue(alpha),
    s"colour channels must be in [0, 255], got ($red, $green, $blue, $alpha)"
  )

  /** True when fully opaque. */
  def opaque: Boolean = alpha >= Color.MaxChannel

  /** The same colour at a new alpha, clamped to `[0, 255]` — unlike the constructor, which rejects
    * out-of-range channels.
    */
  def withAlpha(a: Int): Color = copy(alpha = Color.clampChannel(a))

  /** Reduces the alpha by `amount` in `[0, 1]` — `fadeOut(0.5)` is half as opaque.
    *
    * @throws IllegalArgumentException
    *   if `amount` is NaN.
    */
  def fadeOut(amount: Double): Color =
    require(!amount.isNaN, s"fade amount must not be NaN, got $amount")
    copy(alpha = Color.clampChannel((alpha * (1 - amount)).round))

  /** Mixes `amount` (`[0, 1]`) of `other` into this colour; an out-of-range or infinite `amount` clamps.
    *
    * @throws IllegalArgumentException
    *   if `amount` is NaN.
    */
  def blend(other: Color, amount: Double): Color =
    val t = Color.clampUnitChecked("blend amount", amount)
    Color(
      mix(red, other.red, t),
      mix(green, other.green, t),
      mix(blue, other.blue, t),
      mix(alpha, other.alpha, t)
    )

  /** Toward white.
    *
    * @throws IllegalArgumentException
    *   if `amount` is NaN.
    */
  def lighten(amount: Double): Color = blend(Color.White, amount)

  /** Toward black.
    *
    * @throws IllegalArgumentException
    *   if `amount` is NaN.
    */
  def darken(amount: Double): Color = blend(Color.Black, amount)

  /** Rotates the hue by `degrees` around the colour wheel, keeping saturation, lightness and alpha.
    *
    * @throws IllegalArgumentException
    *   if `degrees` is not finite.
    */
  def spin(degrees: Double): Color =
    val (h, s, l) = hsl
    Color.hsl(h + degrees, s, l, alpha)

  /** The colour opposite on the wheel — [[spin]] by 180°. */
  def complement: Color = spin(180)

  /** More vivid: pushes saturation up by `amount` in `[0, 1]`.
    *
    * @throws IllegalArgumentException
    *   if `amount` is NaN.
    */
  def saturate(amount: Double): Color =
    val t = Color.clampUnitChecked("saturate amount", amount)
    val (h, s, l) = hsl
    Color.hsl(h, s + (1 - s) * t, l, alpha)

  /** Less vivid: pulls saturation down by `amount` in `[0, 1]`. `desaturate(1)` is grey.
    *
    * @throws IllegalArgumentException
    *   if `amount` is NaN.
    */
  def desaturate(amount: Double): Color =
    val t = Color.clampUnitChecked("desaturate amount", amount)
    val (h, s, l) = hsl
    Color.hsl(h, s * (1 - t), l, alpha)

  /** This colour's hue (degrees), saturation and lightness (`[0, 1]`). */
  def hsl: (Double, Double, Double) =
    val r = Color.toUnit(red)
    val g = Color.toUnit(green)
    val b = Color.toUnit(blue)
    val max = math.max(r, math.max(g, b))
    val min = math.min(r, math.min(g, b))
    val l = (max + min) / 2
    if max == min then (0.0, 0.0, l)
    else
      val d = max - min
      val s = if l > 0.5 then d / (2 - max - min) else d / (max + min)
      val h =
        if max == r then (g - b) / d + (if g < b then 6 else 0)
        else if max == g then (b - r) / d + 2
        else (r - g) / d + 4
      (h * 60, s, l)

  /** This colour as an OpenCV [[Scalar]] **in BGR channel order** — the bridge from the RGBA [[Picture]]
    * palette to the BGR values the `Image` drawing verbs and the `org.opencv.*` ops take. The name says the
    * order because getting it wrong compiles fine and paints red as blue. The alpha is dropped (a `Scalar`'s
    * fourth channel is not an alpha the drawing verbs honour); pre-blend with [[fadeOut]]/[[blend]] if you
    * need it baked in.
    */
  def toBgrScalar: Scalar = Scalar(blue.toDouble, green.toDouble, red.toDouble)

  // No callers remain: kept only because the 0.4.x jars expose it in bytecode and the japicmp gate
  // (ci/binary-compatibility.py) forbids removing it. Use [[toBgrScalar]].
  private[scalacv] def toBgr: Scalar = toBgrScalar

  private def mix(a: Int, b: Int, t: Double): Int = (a + (b - a) * t).round.toInt

object Color:

  /** Clamps `v` into `[0, 1]`, so `±Infinity` and out-of-range values saturate; NaN has no place to clamp to
    * and is rejected, naming the parameter.
    */
  private inline def clampUnitChecked(name: String, v: Double): Double =
    require(!v.isNaN, s"$name must not be NaN, got $v")
    math.max(0.0, math.min(1.0, v))

  /** The largest channel value: fully saturated, or fully opaque for alpha. */
  private[graphs] inline val MaxChannel = 255

  /** A channel value as a fraction of [[MaxChannel]], in `[0, 1]` for a valid channel. */
  private[graphs] def toUnit(channel: Int): Double = channel / MaxChannel.toDouble

  /** A `[0, 1]` fraction scaled to the nearest channel value; the caller clamps or validates the result. */
  private def fromUnit(v: Double): Int = (v * MaxChannel).round.toInt

  /** True when `v` is a valid channel value in `[0, 255]`. */
  private inline def isChannelValue(v: Int): Boolean = v >= 0 && v <= MaxChannel

  /** Clamps a channel value into `[0, 255]`. */
  private inline def clampChannel(v: Int): Int = math.max(0, math.min(MaxChannel, v))

  // Clamps before narrowing: a rounded Double can exceed Int range and wrap on `.toInt`.
  private[graphs] def clampChannel(v: Long): Int = math.max(0L, math.min(MaxChannel.toLong, v)).toInt

  /** An opaque colour from its red, green and blue channels.
    *
    * @throws IllegalArgumentException
    *   if a channel is outside `[0, 255]`.
    */
  def rgb(red: Int, green: Int, blue: Int): Color = Color(red, green, blue)

  /** A colour from its red, green, blue and alpha channels.
    *
    * @throws IllegalArgumentException
    *   if a channel is outside `[0, 255]`.
    */
  def rgba(red: Int, green: Int, blue: Int, alpha: Int): Color = Color(red, green, blue, alpha)

  /** A shade of grey.
    *
    * @throws IllegalArgumentException
    *   if `value` is outside `[0, 255]`.
    */
  def gray(value: Int): Color = Color(value, value, value)

  /** From hue (degrees), saturation and lightness (`[0, 1]`) — the natural space for generating palettes. The
    * hue wraps around the wheel; a non-finite hue is a precondition violation (`IllegalArgumentException`),
    * not a silent grey.
    *
    * @throws IllegalArgumentException
    *   if `hue` is not finite, `saturation` or `lightness` is NaN, or `alpha` is outside `[0, 255]`; a
    *   zero-saturation grey clamps `alpha` instead.
    */
  def hsl(hue: Double, saturation: Double, lightness: Double, alpha: Int = 255): Color =
    require(hue.isFinite, s"hue must be finite, got $hue")
    val h = ((hue % 360) + 360) % 360 / 360.0
    val s = clampUnitChecked("saturation", saturation)
    val l = clampUnitChecked("lightness", lightness)
    if s == 0 then gray(fromUnit(l)).withAlpha(alpha)
    else
      val q = if l < 0.5 then l * (1 + s) else l + s - l * s
      val p = 2 * l - q
      def channel(t0: Double): Int =
        val t = (t0 % 1 + 1) % 1
        val v =
          if t < 1.0 / 6 then p + (q - p) * 6 * t
          else if t < 1.0 / 2 then q
          else if t < 2.0 / 3 then p + (q - p) * (2.0 / 3 - t) * 6
          else p
        fromUnit(v)
      Color(channel(h + 1.0 / 3), channel(h), channel(h - 1.0 / 3), alpha)

  /** A categorical palette: `n` colours spaced evenly around the hue wheel — distinct labels for distinct
    * series, tracks or classes.
    *
    * @throws IllegalArgumentException
    *   if `n` is negative, or `saturation` or `lightness` is NaN (when `n > 0`).
    */
  def wheel(n: Int, saturation: Double = 0.65, lightness: Double = 0.55): Seq[Color] =
    require(n >= 0, s"a palette cannot have a negative size, got $n")
    (0 until n).map(i => hsl(360.0 * i / math.max(1, n), saturation, lightness))

  /** A sequential palette: `n` colours blended evenly from `from` to `to` — the honest choice for ordered
    * data (a heat scale, a gradient fill).
    *
    * @throws IllegalArgumentException
    *   if `n` is negative.
    */
  def ramp(from: Color, to: Color, n: Int): Seq[Color] =
    require(n >= 0, s"a palette cannot have a negative size, got $n")
    if n <= 1 then Seq(from).take(n)
    else (0 until n).map(i => from.blend(to, i.toDouble / (n - 1)))

  /** A ready-made set of eight distinct hues — a sensible default for categorical charts. */
  val categorical: Seq[Color] = wheel(8)

  val Transparent: Color = Color(0, 0, 0, 0)
  val Black: Color = Color(0, 0, 0)
  val White: Color = Color(255, 255, 255)
  val Gray: Color = Color(128, 128, 128)
  val LightGray: Color = Color(200, 200, 200)
  val DarkGray: Color = Color(64, 64, 64)
  val Red: Color = Color(220, 40, 40)
  val Green: Color = Color(40, 200, 80)
  val Blue: Color = Color(50, 110, 230)
  val Yellow: Color = Color(240, 210, 50)
  val Orange: Color = Color(240, 150, 40)
  val Purple: Color = Color(150, 80, 200)
  val Pink: Color = Color(240, 120, 170)
  val Cyan: Color = Color(40, 200, 220)
  val Magenta: Color = Color(220, 60, 200)

/** The reverse of [[Color.toBgrScalar]]: read an OpenCV BGR [[Scalar]] into the RGBA [[Color]] palette, for
  * handing an OpenCV colour to the [[Picture]] graphics layer. Channels are rounded and clamped to
  * `[0, 255]`; the result is fully opaque (a `Scalar`'s fourth channel is not a reliable alpha, so it is not
  * carried over). An extension rather than a method on `Scalar` so the core `Scalar` type stays free of any
  * dependency on this graphics-layer palette.
  */
extension (self: Scalar)
  /** @throws IllegalArgumentException if any BGR channel is NaN. */
  def toColor: Color =
    def channel(v: Double): Int =
      require(!v.isNaN, s"scalar channel must not be NaN, got $self")
      Color.clampChannel(v.round)
    Color(red = channel(self.v2), green = channel(self.v1), blue = channel(self.v0))
