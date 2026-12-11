package scalacv.vision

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
  */
final class OccupancyGrid private (val cols: Int, val rows: Int, val resolution: Double):

  import OccupancyGrid.{Clamp, LogHit, LogMiss}
  import java.math.{BigDecimal as Decimal, MathContext}

  /** A clipping parameter kept as an exact `numerator / denominator` fraction. */
  private final case class Fraction(numerator: Decimal, denominator: Decimal)

  /** A ray clipped to the grid: the cells it enters and leaves at, and whether the obstacle itself lies
    * inside the grid (so the leave cell is a hit rather than just the boundary).
    */
  private final case class ClippedRay(enterX: Int, enterY: Int, leaveX: Int, leaveY: Int, hitInside: Boolean)

  /** The largest cell index on each axis, exact, for clipping rays against the grid. */
  private val maxX = Decimal.valueOf(cols.toLong - 1)
  private val maxY = Decimal.valueOf(rows.toLong - 1)

  private val logOdds = Array.fill(cols * rows)(0.0)

  /** The `(column, row)` cell containing world point `(x, y)`, rounded to nearest (ties toward +infinity).
    * The grid is centred on the origin.
    *
    * @throws IllegalArgumentException
    *   if a coordinate, or its scaled cell index, is nonfinite or outside the `Int` range.
    */
  def cellOf(x: Double, y: Double): (Int, Int) =
    def checked(value: Double, offset: Int): Int =
      require(
        value.isFinite && (value / resolution).isFinite,
        s"grid coordinates must be finite, got $value at resolution $resolution"
      )
      val rounded = math.round(value / resolution).toDouble + offset
      require(
        rounded >= Int.MinValue && rounded <= Int.MaxValue,
        s"grid coordinate $value exceeds Int range at resolution $resolution"
      )
      rounded.toInt
    (checked(x, cols / 2), checked(y, rows / 2))

  /** Records an obstacle (a "hit") at world `(x, y)`.
    *
    * @throws IllegalArgumentException
    *   as [[cellOf]].
    */
  def hit(x: Double, y: Double): Unit =
    val (cx, cy) = cellOf(x, y)
    bump(cx, cy, LogHit)

  /** Records free space (a "miss") at world `(x, y)`.
    *
    * @throws IllegalArgumentException
    *   as [[cellOf]].
    */
  def miss(x: Double, y: Double): Unit =
    val (cx, cy) = cellOf(x, y)
    bump(cx, cy, -LogMiss)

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

  private def clippedRay(
      fromX: Double,
      fromY: Double,
      obstacleX: Double,
      obstacleY: Double
  ): Option[ClippedRay] =
    require(
      Seq(fromX, fromY, obstacleX, obstacleY).forall(_.isFinite),
      s"ray coordinates must be finite, got ($fromX, $fromY) to ($obstacleX, $obstacleY)"
    )
    def coordinate(value: Double, offset: Int): Decimal =
      val scaled = value / resolution
      require(
        scaled.isFinite,
        s"ray coordinate $value exceeds finite grid coordinate range at resolution $resolution"
      )
      val rounded =
        if scaled >= Long.MinValue.toDouble && scaled < Long.MaxValue.toDouble then
          Decimal.valueOf(math.round(scaled))
        else Decimal.valueOf(scaled) // beyond Long range a finite Double has no fractional component
      rounded.add(Decimal.valueOf(offset.toLong))
    val x0 = coordinate(fromX, cols / 2)
    val y0 = coordinate(fromY, rows / 2)
    val x1 = coordinate(obstacleX, cols / 2)
    val y1 = coordinate(obstacleY, rows / 2)
    val dx = x1.subtract(x0)
    val dy = y1.subtract(y0)
    clipFractions(dx, dy, x0, y0).map: (enter, leave) =>
      def endpoint(origin: Decimal, delta: Decimal, t: Fraction, max: Int): Int =
        val v =
          origin
            .multiply(t.denominator)
            .add(delta.multiply(t.numerator))
            .divide(t.denominator, MathContext.DECIMAL128)
            .doubleValue()
        math.max(0L, math.min(max.toLong, math.round(v))).toInt
      val ax = endpoint(x0, dx, enter, cols - 1)
      val ay = endpoint(y0, dy, enter, rows - 1)
      val bx = endpoint(x0, dx, leave, cols - 1)
      val by = endpoint(y0, dy, leave, rows - 1)
      val hitInside =
        x1.signum() >= 0 && x1.compareTo(maxX) <= 0 && y1.signum() >= 0 && y1.compareTo(maxY) <= 0
      ClippedRay(ax, ay, bx, by, hitInside)

  private def clipFractions(
      dx: Decimal,
      dy: Decimal,
      x0: Decimal,
      y0: Decimal
  ): Option[(Fraction, Fraction)] =
    // Keep clipping parameters as exact fractions. Double interpolation collapses both endpoints
    // onto the same cell for very distant rays (e.g. +/-1e100); only bounded endpoints are rounded.
    var enter = Fraction(Decimal.ZERO, Decimal.ONE)
    var leave = Fraction(Decimal.ONE, Decimal.ONE)
    def compare(a: Fraction, b: Fraction): Int =
      a.numerator.multiply(b.denominator).compareTo(b.numerator.multiply(a.denominator))
    def clip(p: Decimal, q: Decimal): Boolean =
      if p.signum() == 0 then q.signum() >= 0
      else
        if p.signum() < 0 then
          val t = Fraction(q.negate(), p.negate())
          if compare(t, enter) > 0 then enter = t
        else
          val t = Fraction(q, p)
          if compare(t, leave) < 0 then leave = t
        compare(enter, leave) <= 0
    if clip(dx.negate(), x0) && clip(dx, maxX.subtract(x0)) &&
      clip(dy.negate(), y0) && clip(dy, maxY.subtract(y0))
    then Some((enter, leave))
    else None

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
  def isOccupied(x: Double, y: Double, threshold: Double = 0.5): Boolean =
    require(!threshold.isNaN, "threshold must not be NaN")
    probability(x, y) >= threshold

  /** Renders the grid as a grayscale [[Image]]: occupied → white, free → black, unknown → mid-grey. */
  def toImage: Image =
    // The pixels are built before the Mat, not after. Between a raw `Mat(...)` and the `Managed` that
    // adopts it there is no owner, so anything thrown in that window strands a native buffer — and
    // allocating a rows×cols JVM array is exactly the kind of thing that throws (OutOfMemoryError on a
    // large grid). Filling first leaves no window at all, which is cheaper than the try/catch that
    // `Interop.toMat` needs for the same hazard where the order cannot be swapped.
    val bytes = logOdds.map(l => (sigmoid(l) * 255).toByte)
    // Under `Cv.orThrow` so an allocation OpenCV refuses (an enormous grid) is the documented
    // `CvError.NativeCall` naming this method, not a raw CvException.
    val mat = Cv.orThrow("OccupancyGrid.toImage")(Mat(rows, cols, CvType.CV_8UC1))
    val handle = Managed(mat)
    Cleanup.releasingOnFailure(handle.release()):
      mat.put(0, 0, bytes): Unit
      Image.wrap(handle)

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
