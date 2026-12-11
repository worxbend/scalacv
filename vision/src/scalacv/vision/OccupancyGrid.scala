package scalacv.vision

import java.math.{BigDecimal as Decimal, MathContext}

import scala.annotation.tailrec

import org.opencv.core.{CvType, Mat}

import scalacv.*

/** A 2D occupancy grid — a top-down map of free vs. occupied space, accumulated from range/obstacle
  * observations over time.
  *
  * This is the map [[Navigator]]'s reflex lacks and a planner needs. Each cell holds a **log-odds** estimate
  * that it is occupied: an obstacle reading nudges a cell toward occupied, seeing through empty space nudges
  * the cells along the way toward free, and repeated evidence accumulates and clamps. World coordinates (in
  * metres, say) are quantised to cells by `resolution`, with the grid centred on the origin.
  *
  * Feed it from stereo/obstacle readings — a robot at a known pose turns each [[Obstacle]] into a ray via
  * [[observe]]. It is a plain in-memory structure (no native memory); [[toImage]] renders it for viewing.
  *
  * Mutable and not thread-safe: [[hit]], [[miss]] and [[observe]] update the grid in place, so confine an
  * instance to one thread or synchronise access externally.
  */
final class OccupancyGrid private (val cols: Int, val rows: Int, val resolution: Double):

  import OccupancyGrid.{Clamp, DefaultOccupiedThreshold, LogHit, LogMiss, MaxIntCell, MinIntCell}

  /** A clipping parameter kept as an exact `numerator / denominator` fraction. */
  private final case class Fraction(numerator: Decimal, denominator: Decimal)

  /** The parametric span `[enter, leave]` of a ray that survives clipping so far. */
  private final case class Interval(enter: Fraction, leave: Fraction)

  /** A ray clipped to the grid: the cells it enters and leaves at, and whether the obstacle itself lies
    * inside the grid (so the leave cell is a hit rather than just the boundary).
    */
  private final case class ClippedRay(enterX: Int, enterY: Int, leaveX: Int, leaveY: Int, hitInside: Boolean)

  /** The largest cell index on each axis, exact, for clipping rays against the grid. */
  private val maxX = Decimal.valueOf(cols.toLong - 1)
  private val maxY = Decimal.valueOf(rows.toLong - 1)

  /** The cell index world coordinate 0 maps to on each axis: the grid is centred on the origin. */
  private val centreX = cols / 2
  private val centreY = rows / 2

  private val logOdds = Array.fill(cols * rows)(0.0)

  /** The `(column, row)` cell containing world point `(x, y)`, rounded to nearest (ties toward +infinity).
    * The grid is centred on the origin.
    *
    * @throws IllegalArgumentException
    *   if a coordinate, or its scaled cell index, is nonfinite or outside the `Int` range.
    */
  def cellOf(x: Double, y: Double): (Int, Int) =
    def checked(value: Double, offset: Int): Int =
      val cell =
        scaledCell(value, offset, s"grid coordinates must be finite, got $value at resolution $resolution")
      require(
        cell.compareTo(MinIntCell) >= 0 && cell.compareTo(MaxIntCell) <= 0,
        s"grid coordinate $value exceeds Int range at resolution $resolution"
      )
      cell.intValue()
    (checked(x, centreX), checked(y, centreY))

  /** Records an obstacle (a "hit") at world `(x, y)`.
    *
    * @throws IllegalArgumentException
    *   as [[cellOf]].
    */
  def hit(x: Double, y: Double): Unit =
    val (cx, cy) = cellOf(x, y)
    bump(cx, cy, LogHit)

  /** [[hit(x:Double,y:Double)* hit(x, y)]] at world point `at`.
    *
    * @throws IllegalArgumentException
    *   as [[cellOf]].
    */
  def hit(at: Point): Unit = hit(at.x, at.y)

  /** Records free space (a "miss") at world `(x, y)`.
    *
    * @throws IllegalArgumentException
    *   as [[cellOf]].
    */
  def miss(x: Double, y: Double): Unit =
    val (cx, cy) = cellOf(x, y)
    bump(cx, cy, -LogMiss)

  /** [[miss(x:Double,y:Double)* miss(x, y)]] at world point `at`.
    *
    * @throws IllegalArgumentException
    *   as [[cellOf]].
    */
  def miss(at: Point): Unit = miss(at.x, at.y)

  /** Integrates one range reading: the cells along the ray from the sensor at `(fromX, fromY)` to the
    * obstacle at `(obstacleX, obstacleY)` are marked free, and an in-grid obstacle cell is occupied. Clips
    * before incremental traversal, so work is bounded by grid size. An outside obstacle never turns the
    * clipped boundary into a hit. Nonfinite inputs or division overflow are rejected.
    *
    * @throws IllegalArgumentException
    *   if a coordinate, or its scaled cell index, is nonfinite.
    */
  def observe(fromX: Double, fromY: Double, obstacleX: Double, obstacleY: Double): Unit =
    clippedRay(fromX, fromY, obstacleX, obstacleY).foreach: ray =>
      bresenham(ray.enterX, ray.enterY, ray.leaveX, ray.leaveY): (cx, cy) =>
        val isHit = ray.hitInside && cx == ray.leaveX && cy == ray.leaveY
        bump(cx, cy, if isHit then LogHit else -LogMiss)

  /** [[observe(fromX:Double,fromY:Double,obstacleX:Double,obstacleY:Double)* observe]] with the sensor at
    * world point `from` and the obstacle at `obstacle`.
    *
    * @throws IllegalArgumentException
    *   if a coordinate, or its scaled cell index, is nonfinite.
    */
  def observe(from: Point, obstacle: Point): Unit = observe(from.x, from.y, obstacle.x, obstacle.y)

  private def clippedRay(
      fromX: Double,
      fromY: Double,
      obstacleX: Double,
      obstacleY: Double
  ): Option[ClippedRay] =
    require(
      fromX.isFinite && fromY.isFinite && obstacleX.isFinite && obstacleY.isFinite,
      s"ray coordinates must be finite, got ($fromX, $fromY) to ($obstacleX, $obstacleY)"
    )
    def coordinate(value: Double, offset: Int): Decimal =
      scaledCell(
        value,
        offset,
        s"ray coordinate $value exceeds finite grid coordinate range at resolution $resolution"
      )
    val x0 = coordinate(fromX, centreX)
    val y0 = coordinate(fromY, centreY)
    val x1 = coordinate(obstacleX, centreX)
    val y1 = coordinate(obstacleY, centreY)
    val dx = x1.subtract(x0)
    val dy = y1.subtract(y0)
    clipFractions(dx, dy, x0, y0).map: interval =>
      def endpoint(origin: Decimal, delta: Decimal, t: Fraction, max: Int): Int =
        val v =
          origin
            .multiply(t.denominator)
            .add(delta.multiply(t.numerator))
            .divide(t.denominator, MathContext.DECIMAL128)
            .doubleValue()
        math.max(0L, math.min(max.toLong, math.round(v))).toInt
      val ax = endpoint(x0, dx, interval.enter, cols - 1)
      val ay = endpoint(y0, dy, interval.enter, rows - 1)
      val bx = endpoint(x0, dx, interval.leave, cols - 1)
      val by = endpoint(y0, dy, interval.leave, rows - 1)
      val hitInside =
        x1.signum() >= 0 && x1.compareTo(maxX) <= 0 && y1.signum() >= 0 && y1.compareTo(maxY) <= 0
      ClippedRay(ax, ay, bx, by, hitInside)

  private def clipFractions(
      dx: Decimal,
      dy: Decimal,
      x0: Decimal,
      y0: Decimal
  ): Option[Interval] =
    // Keep clipping parameters as exact fractions. Double interpolation collapses both endpoints
    // onto the same cell for very distant rays (e.g. +/-1e100); only bounded endpoints are rounded.
    val whole = Interval(Fraction(Decimal.ZERO, Decimal.ONE), Fraction(Decimal.ONE, Decimal.ONE))
    for
      left <- clip(whole, dx.negate(), x0)
      right <- clip(left, dx, maxX.subtract(x0))
      top <- clip(right, dy.negate(), y0)
      bottom <- clip(top, dy, maxY.subtract(y0))
    yield bottom

  /** Liang–Barsky clip of `interval` against one edge `p * t <= q`; `None` once nothing of the ray is left.
    */
  private def clip(interval: Interval, p: Decimal, q: Decimal): Option[Interval] =
    if p.signum() == 0 then Option.when(q.signum() >= 0)(interval)
    else
      val narrowed =
        if p.signum() < 0 then
          val t = Fraction(q.negate(), p.negate())
          if compare(t, interval.enter) > 0 then interval.copy(enter = t) else interval
        else
          val t = Fraction(q, p)
          if compare(t, interval.leave) < 0 then interval.copy(leave = t) else interval
      Option.when(compare(narrowed.enter, narrowed.leave) <= 0)(narrowed)

  private def compare(a: Fraction, b: Fraction): Int =
    a.numerator.multiply(b.denominator).compareTo(b.numerator.multiply(a.denominator))

  /** World coordinate `value` as an exact cell index: scaled by `resolution`, rounded to nearest (ties toward
    * +infinity), shifted by `offset`.
    *
    * @throws IllegalArgumentException
    *   with `finiteMessage` if `value` or its scaled index is nonfinite.
    */
  private def scaledCell(value: Double, offset: Int, finiteMessage: => String): Decimal =
    val scaled = value / resolution
    require(value.isFinite && scaled.isFinite, finiteMessage)
    val rounded =
      if scaled >= Long.MinValue.toDouble && scaled < Long.MaxValue.toDouble then
        Decimal.valueOf(math.round(scaled))
      else Decimal.valueOf(scaled) // beyond Long range a finite Double has no fractional component
    rounded.add(Decimal.valueOf(offset.toLong))

  /** Occupancy probability in `[0, 1]` at world `(x, y)` — `0.5` for an unobserved or out-of-bounds cell.
    *
    * @throws IllegalArgumentException
    *   as [[cellOf]].
    */
  def probability(x: Double, y: Double): Double =
    val (cx, cy) = cellOf(x, y)
    if !inBounds(cx, cy) then 0.5 else sigmoid(logOdds(cy * cols + cx))

  /** Whether world `(x, y)` is believed occupied at or above `threshold`.
    *
    * @throws IllegalArgumentException
    *   if `threshold` is NaN, or as [[cellOf]].
    */
  def isOccupied(x: Double, y: Double, threshold: Double = DefaultOccupiedThreshold): Boolean =
    require(!threshold.isNaN, "threshold must not be NaN")
    probability(x, y) >= threshold

  /** [[probability(x:Double,y:Double)* probability(x, y)]] at world point `at`.
    *
    * @throws IllegalArgumentException
    *   as [[cellOf]].
    */
  def probability(at: Point): Double = probability(at.x, at.y)

  /** [[isOccupied(x:Double,y:Double,threshold:Double)* isOccupied(x, y)]] at world point `at`, with the
    * default `0.5` threshold.
    *
    * @throws IllegalArgumentException
    *   as [[cellOf]].
    */
  def isOccupied(at: Point): Boolean = isOccupied(at.x, at.y, DefaultOccupiedThreshold)

  /** [[isOccupied(x:Double,y:Double,threshold:Double)* isOccupied(x, y, threshold)]] at world point `at`.
    *
    * @throws IllegalArgumentException
    *   if `threshold` is NaN, or as [[cellOf]].
    */
  def isOccupied(at: Point, threshold: Double): Boolean = isOccupied(at.x, at.y, threshold)

  /** Renders the grid as a grayscale [[Image]]: occupied → white, free → black, unknown → mid-grey.
    *
    * The result is a fresh snapshot, owned by the caller, who must close it; later updates do not change it.
    *
    * @throws CvError.NativeCall
    *   if OpenCV cannot allocate or fill the image (for example, an enormous grid).
    */
  def toImage: Image =
    // The pixels are built before the Mat, not after. Between a raw `Mat(...)` and the `Managed` that
    // adopts it there is no owner, so anything thrown in that window strands a native buffer — and
    // allocating a rows×cols JVM array is exactly the kind of thing that throws (OutOfMemoryError on a
    // large grid). Filling first leaves no window at all, which is cheaper than the try/catch that
    // `Interop.toMat` needs for the same hazard where the order cannot be swapped.
    val bytes = logOdds.map(l => (sigmoid(l) * 255).toByte)
    // Under `Cv.orThrow` so an allocation OpenCV refuses (an enormous grid) is the documented
    // `CvError.NativeCall` naming this method, not a raw CvException.
    Image.wrap(
      Managed(
        Mats.fillNative("OccupancyGrid.toImage")(Mat(rows, cols, CvType.CV_8UC1))(_.put(0, 0, bytes): Unit)
      )
    )

  private def sigmoid(l: Double): Double = 1.0 - 1.0 / (1.0 + math.exp(l))

  private def inBounds(cx: Int, cy: Int): Boolean = cx >= 0 && cx < cols && cy >= 0 && cy < rows

  private def bump(cx: Int, cy: Int, delta: Double): Unit =
    if inBounds(cx, cy) then
      val i = cy * cols + cx
      logOdds(i) = math.max(-Clamp, math.min(Clamp, logOdds(i) + delta))

  /** Integer Bresenham line — the cells a ray passes through, endpoints included. */
  private def bresenham(x0: Int, y0: Int, x1: Int, y1: Int)(visit: (Int, Int) => Unit): Unit =
    val dx = math.abs(x1 - x0)
    val dy = -math.abs(y1 - y0)
    val sx = if x0 < x1 then 1 else -1
    val sy = if y0 < y1 then 1 else -1
    @tailrec
    def step(x: Int, y: Int, err: Long): Unit =
      visit(x, y)
      if x != x1 || y != y1 then
        val e2 = 2 * err
        val stepsX = e2 >= dy
        val stepsY = e2 <= dx
        val errAfterX = if stepsX then err + dy else err
        step(
          if stepsX then x + sx else x,
          if stepsY then y + sy else y,
          if stepsY then errAfterX + dx else errAfterX
        )
    step(x0, y0, dx.toLong + dy)

object OccupancyGrid:

  /** The `Int` range [[OccupancyGrid.cellOf]] can return, exact, for range-checking a scaled cell index. */
  private val MinIntCell = Decimal.valueOf(Int.MinValue.toLong)
  private val MaxIntCell = Decimal.valueOf(Int.MaxValue.toLong)

  /** The log-odds a single obstacle reading adds to a cell. */
  private val LogHit = 0.85

  /** The log-odds a single see-through reading subtracts from a cell. Smaller than [[LogHit]] on purpose:
    * seeing nothing is weaker evidence of free space than a return is of an obstacle.
    */
  private val LogMiss = 0.4

  /** The bound each cell's log-odds is clamped to, so a long run of identical readings cannot saturate a cell
    * beyond what a few contrary ones can undo.
    */
  private val Clamp = 4.0

  /** The probability at or above which [[OccupancyGrid.isOccupied]] calls a cell occupied by default. */
  private val DefaultOccupiedThreshold = 0.5

  /** A `cols`×`rows` grid, each cell `resolution` world-units square, centred on the origin.
    *
    * @throws IllegalArgumentException
    *   if `cols` or `rows` is not positive, `cols * rows` exceeds `Int.MaxValue`, or `resolution` is not
    *   finite and positive.
    */
  def apply(cols: Int, rows: Int, resolution: Double = 0.05): OccupancyGrid =
    require(cols > 0 && rows > 0, s"a grid needs positive dimensions, got ${cols}x$rows")
    // cols*rows sizes the backing arrays; check it fits an Int before it silently overflows to a
    // negative size and throws a bare NegativeArraySizeException instead of this named error.
    require(
      cols.toLong * rows <= Int.MaxValue,
      s"grid ${cols}x$rows has too many cells (${cols.toLong * rows}) to address"
    )
    require(resolution.isFinite && resolution > 0, s"resolution must be positive, got $resolution")
    new OccupancyGrid(cols, rows, resolution)
