package scalacv

import java.util.ArrayList

import scala.annotation.tailrec
import scala.jdk.CollectionConverters.ListHasAsScala

import org.opencv.core.{Mat, MatOfInt, MatOfPoint, MatOfPoint2f, Point as CvPoint}
import org.opencv.imgproc.Imgproc

/** One connected outline, copied out of native memory.
  *
  * OpenCV hands contours back as a `java.util.List[MatOfPoint]` — a list of live native handles the caller is
  * expected to free individually. That is the single most reliable leak in the OpenCV Java API: nothing in
  * the signature says the list owns anything, and the objects survive every reasonable-looking use of the
  * result. So [[findContours]] copies the points across the boundary and frees the natives before it returns,
  * and this type is ordinary immutable Scala data with no pointer behind it. It stays valid after the source
  * Mat is released.
  *
  * The points ([[Point]] carries `Double`) come back whole: `findContours` produces `CV_32SC2`, so every
  * coordinate is an integer that happens to be widened. A hand-built contour may carry fractional points, and
  * every measurement honours them.
  *
  * Construction copies the points into an immutable `Vector` (see the companion's `apply`): the metrics are
  * lazy, so a `Contour` that merely retained the caller's `Seq` would see a mutable buffer's later edits
  * halfway through a measurement chain, and `convexHull` indexes into the points once per hull vertex —
  * constant-time against a `Vector`, quadratic against a `List`.
  */
final case class Contour(points: Seq[Point]):

  /** True for a contour with no points. Only reachable if one is constructed by hand — OpenCV never emits
    * one.
    */
  def isEmpty: Boolean = points.isEmpty

  /** The upright bounding box, as OpenCV computes it.
    *
    * Delegates to `Imgproc.boundingRect` rather than taking min/max in Scala, because OpenCV's box is
    * *inclusive* of the extreme pixels — a contour spanning x = 10..29 has `width == 20`, not 19 — and
    * re-deriving that convention by hand is how the two drift apart.
    *
    * An empty contour yields a zero rect instead of reaching native code, which would throw.
    *
    * @throws IllegalArgumentException
    *   if a point is non-finite or outside `Int` range: native code casts each coordinate to `int`, so the
    *   box would be built from wrapped values.
    */
  lazy val boundingRect: Rect =
    if isEmpty then Rect(0, 0, 0, 0)
    else
      Preconditions.requireRasterPoints("boundingRect", points)
      val (minX, maxX, minY, maxY) =
        points.foldLeft((Long.MaxValue, Long.MinValue, Long.MaxValue, Long.MinValue)):
          case ((lx, hx, ly, hy), p) =>
            val x = math.floor(p.x).toLong
            val y = math.floor(p.y).toLong
            (math.min(lx, x), math.max(hx, x), math.min(ly, y), math.max(hy, y))
      require(
        maxX - minX + 1L <= Int.MaxValue && maxY - minY + 1L <= Int.MaxValue,
        s"boundingRect span exceeds Int.MaxValue: x=[$minX..$maxX], y=[$minY..$maxY]"
      )
      withFlooredPointMat(m => Rect.from(Cv.orThrow("boundingRect")(Imgproc.boundingRect(m))))

  /** Enclosed area in pixels, via the shoelace formula (`Imgproc.contourArea`).
    *
    * Not the same number as the pixel count of the filled shape, and not the same as `boundingRect.area`:
    * area is measured between the *centres* of the boundary pixels, so a filled 100x50 rectangle drawn into a
    * Mat reports 99 x 49 = 4851. Always non-negative — the signed variant is deliberately not exposed, since
    * its sign reports point ordering rather than anything about the shape.
    * @throws IllegalArgumentException
    *   if a point is non-finite or outside `Float` range.
    */
  lazy val area: Double =
    Preconditions.requireFloatPoints("area", points)
    if isEmpty then 0.0
    else withPoint2fMat(m => Cv.orThrow("contourArea")(Imgproc.contourArea(m)))

  /** Closed perimeter (`Imgproc.arcLength` with `closed = true`).
    *
    * Closed is the only sensible default for something `findContours` produced: those are always closed
    * curves, and asking for the open length of one silently drops the final edge.
    *
    * @throws IllegalArgumentException
    *   if a point is non-finite or outside `Float` range.
    */
  lazy val perimeter: Double =
    Preconditions.requireFloatPoints("perimeter", points)
    if isEmpty then 0.0
    else withPoint2fMat(m => Cv.orThrow("arcLength")(Imgproc.arcLength(m, true)))

  /** The centroid (centre of mass) from image moments, or `None` where it is undefined: an empty contour, or
    * a zero-area one (`m00 == 0` — a single point or a collinear run) where the division would be by zero.
    * `Moments` is plain data (public `double` fields, no native handle), so nothing to free here.
    *
    * @throws IllegalArgumentException
    *   if a point is non-finite or outside `Float` range.
    */
  lazy val centroid: Option[Point] =
    Preconditions.requireFloatPoints("centroid", points)
    if isEmpty then None
    else
      withPoint2fMat: m =>
        val mo = Cv.orThrow("moments")(Imgproc.moments(m))
        if mo.m00 == 0.0 then None
        else Some(Point(mo.m10 / mo.m00, mo.m01 / mo.m00))

  /** The convex hull as a new [[Contour]] — the tightest convex outline enclosing these points. The hull is
    * selected as indices into this contour, which are mapped back to the original points (so the hull's
    * vertices are exactly points of this contour, not re-derived), with OpenCV's default orientation.
    *
    * Whole points within `Int` range go to `Imgproc.convexHull`. Its Java binding takes only an integer
    * `MatOfPoint`, which would truncate fractional coordinates and wrap ones beyond `Int` range, keeping or
    * dropping the wrong vertices, so any other contour is hulled in Scala instead (Andrew's monotone chain,
    * interior collinear points excluded).
    *
    * @throws IllegalArgumentException
    *   if a point is NaN or infinite: no hull is defined for it.
    */
  lazy val convexHull: Contour =
    requireFinitePoints("convexHull")
    if isEmpty then this
    else Contour(hullIndices.iterator.map(i => indexed(i)).toIndexedSeq)

  /** The points as an indexed sequence, for the hull's per-vertex lookups. A no-op for the `Vector` that
    * [[Contour.apply]] builds; it keeps each lookup constant-time even for a `List` handed in through
    * `new Contour(...)` or `copy(points = ...)`.
    */
  private lazy val indexed: IndexedSeq[Point] = points.toIndexedSeq

  /** Finite only, unlike [[Preconditions.requireRasterPoints]]: whole points beyond `Int` range are valid for
    * the Scala hull. The message is by-name, so `points(firstBad)` is only read on failure.
    */
  private def requireFinitePoints(op: String): Unit =
    val firstBad = points.indexWhere(p => !p.isFinite)
    require(firstBad < 0, s"$op: points($firstBad) must be finite, got ${points(firstBad)}")

  private def isWholeRaster: Boolean =
    points.forall(p => p.x.isWhole && p.y.isWhole && Preconditions.inRasterRange(p))

  private def hullIndices: IndexedSeq[Int] =
    if isWholeRaster then
      withPointMat: m =>
        Managed(MatOfInt()).use: idx =>
          Cv.orThrow("convexHull")(Imgproc.convexHull(m, idx))
          idx.toArray.toIndexedSeq
    else monotoneChainHull

  /** Exact 2D cross product `(pa - o) × (pb - o)` sign (`-1.0`, `0.0`, or `1.0`) via `BigDecimal` when the
    * scaled `Double` calculation overflows, underflows, or suffers near-cancellation.
    */
  private def exactCrossSign(o: Point, pa: Point, pb: Point): Double =
    val ox = java.math.BigDecimal(o.x)
    val oy = java.math.BigDecimal(o.y)
    val dx1 = java.math.BigDecimal(pa.x).subtract(ox)
    val dy1 = java.math.BigDecimal(pa.y).subtract(oy)
    val dx2 = java.math.BigDecimal(pb.x).subtract(ox)
    val dy2 = java.math.BigDecimal(pb.y).subtract(oy)
    dx1.multiply(dy2).subtract(dy1.multiply(dx2)).signum().toDouble

  /** Scaled 2D cross product `(pa - o) × (pb - o)` for monotone-chain orientation tests, avoiding
    * `Infinity - Infinity = NaN` on large finite coordinates and falling back to [[exactCrossSign]] on
    * overflow, underflow, or near-cancellation.
    */
  private def orientedCross(o: Point, pa: Point, pb: Point): Double =
    val dx1 = pa.x - o.x
    val dy1 = pa.y - o.y
    val dx2 = pb.x - o.x
    val dy2 = pb.y - o.y
    val scale = math.max(math.max(math.abs(dx1), math.abs(dy1)), math.max(math.abs(dx2), math.abs(dy2)))
    if scale == 0.0 then 0.0
    else if !scale.isFinite then exactCrossSign(o, pa, pb)
    else
      val (sx1, sy1, sx2, sy2) = (dx1 / scale, dy1 / scale, dx2 / scale, dy2 / scale)
      val (p1, p2) = (sx1 * sy2, sy1 * sx2)
      val diff = p1 - p2
      val underflowed =
        (dx1 != 0.0 && sx1 == 0.0) || (dy1 != 0.0 && sy1 == 0.0) ||
          (dx2 != 0.0 && sx2 == 0.0) || (dy2 != 0.0 && sy2 == 0.0) ||
          (sx1 != 0.0 && sy2 != 0.0 && math.abs(p1) < java.lang.Double.MIN_NORMAL) ||
          (sy1 != 0.0 && sx2 != 0.0 && math.abs(p2) < java.lang.Double.MIN_NORMAL)
      val cancellationBound = 1e-12 * math.max(math.abs(p1), math.abs(p2))
      if underflowed || math.abs(diff) <= cancellationBound then exactCrossSign(o, pa, pb)
      else diff

  /** Andrew's monotone chain over the point indices: the lower then the upper chain, each dropping any point
    * that does not make a strict left turn. That order is counter-clockwise with the y axis up, which is the
    * orientation `Imgproc.convexHull` documents for its default `clockwise = false`.
    */
  private def monotoneChainHull: IndexedSeq[Int] =
    given Ordering[Double] = Ordering.Double.TotalOrdering
    val byPosition = indexed.indices.sortBy(i => (indexed(i).x, indexed(i).y)).distinctBy(indexed)
    @tailrec def dropNonLeftTurns(chain: Vector[Int], next: Int): Vector[Int] =
      if chain.size >= 2 && orientedCross(
          indexed(chain(chain.size - 2)),
          indexed(chain.last),
          indexed(next)
        ) <= 0
      then dropNonLeftTurns(chain.init, next)
      else chain
    def halfHull(ordered: IndexedSeq[Int]): Vector[Int] =
      ordered.foldLeft(Vector.empty[Int])((chain, next) => dropNonLeftTurns(chain, next) :+ next)
    if byPosition.size < 3 then byPosition
    else halfHull(byPosition).init ++ halfHull(byPosition.reverse).init

  /** Ramer–Douglas–Peucker simplification: fewer vertices, none more than `epsilon` pixels off the original
    * outline. `epsilon` is usually a small fraction of the [[perimeter]] — `contour.approx(0.02 * perimeter)`
    * turns a noisy quadrilateral back into four corners. `closed` treats the outline as a closed curve, the
    * right default for a `findContours` result.
    *
    * @throws IllegalArgumentException
    *   if `epsilon` is negative or non-finite, or if a point is non-finite or outside `Float` range.
    */
  def approx(epsilon: Double, closed: Boolean = true): Contour =
    require(epsilon.isFinite, s"approx epsilon must be finite, got $epsilon")
    require(epsilon >= 0, s"approx epsilon cannot be negative, got $epsilon")
    Preconditions.requireFloatPoints("approx", points)
    if isEmpty then this
    else
      withPoint2fMat: src =>
        Managed(MatOfPoint2f()).use: dst =>
          Cv.orThrow("approxPolyDP")(Imgproc.approxPolyDP(src, dst, epsilon, closed))
          Contour(dst.toArray.iterator.map(Point.from).toVector)

  /** The points converted to OpenCV's own type, once. Shared by every metric so reading two or three off the
    * same contour does not re-materialise the conversion each time. Lazy, so a `Contour` a caller never
    * measures never pays for it. The native Mats below still cannot be shared — each owns a handle that must
    * be released — but the point conversion feeding them can. An `Array` because that is what `fromArray`
    * spreads without copying; it never leaves this class and is never written after construction.
    */
  private lazy val cvPoints: Array[CvPoint] = points.iterator.map(_.toCv).toArray

  /** Materialises the points as a native integer `MatOfPoint` for the duration of `f`, then frees it. Used by
    * [[convexHull]] (whose Java binding accepts nothing else) and by [[boundingRect]] when all points are
    * whole raster coordinates (avoiding Float32 rounding in `MatOfPoint2f` above `2^24`).
    */
  private def withPointMat[A](f: MatOfPoint => A): A =
    Managed(Mats.fillNative("Contour.points")(MatOfPoint())(_.fromArray(cvPoints*))).use(f)

  /** Materialises the points as a native integer `MatOfPoint` with coordinates floored to match OpenCV's
    * `cvFloor` raster convention without passing fractional `Double` values through Float32 `MatOfPoint2f`
    * (where coordinates near `Int.MaxValue` such as `2147483646.5` would round up to `2147483648.0f`).
    */
  private def withFlooredPointMat[A](f: MatOfPoint => A): A =
    if isWholeRaster then withPointMat(f)
    else
      val floored = points.iterator.map(p => CvPoint(math.floor(p.x), math.floor(p.y))).toArray
      Managed(Mats.fillNative("Contour.points")(MatOfPoint())(_.fromArray(floored*))).use(f)

  /** Materialises the points as a native float `MatOfPoint2f` for the duration of `f`, then frees it. The
    * measuring path: a hand-built contour's fractional coordinates survive, where the integer copy would
    * truncate them, and a `findContours` result measures exactly as before since its points are whole.
    */
  private def withPoint2fMat[A](f: MatOfPoint2f => A): A =
    Managed(Mats.fillNative("Contour.points")(MatOfPoint2f())(_.fromArray(cvPoints*))).use(f)

object Contour:

  /** Builds a contour, copying the points into an immutable `Vector`.
    *
    * This `apply` replaces the case-class-generated one, and the copy is the whole point of that: retaining
    * the caller's `Seq` by reference would make the lazy metrics observe a mutable buffer's later edits, and
    * a `List` would make `convexHull`'s per-vertex indexing quadratic. `Vector.toVector` is the same
    * instance, so contours built from already-immutable data pay nothing. The remaining way to hand in a
    * sequence by reference is `new Contour(...)` or `copy(points = ...)` — explicit, not the default.
    */
  def apply(points: Seq[Point]): Contour = new Contour(points.toVector)

  /** Copies a native contour out. Does **not** free `m` — the caller owns it. */
  private[scalacv] def from(m: MatOfPoint): Contour =
    Contour(m.toArray.iterator.map(Point.from).toVector)

extension (mat: Mat)

  /** Finds contours in a binary image.
    *
    * The input must be single-channel 8-bit (or `CV_32SC1`); anything else raises [[CvError.NativeCall]].
    * Unlike the C++ API this does not modify `mat` — the Java binding copies internally — but treating a
    * thresholded image as consumed is still the safer habit.
    *
    * Every `MatOfPoint` OpenCV allocates, and the hierarchy Mat it fills, are released before this returns.
    * The hierarchy itself is not exposed: it is only meaningful for the nesting-aware retrieval modes, and
    * handing back a raw `Nx1 CV_32SC4` Mat of indices would be exactly the untyped, unmanaged shape this
    * library exists to remove. A typed nesting API can be added later without breaking this one.
    *
    * @param retrieval
    *   which contours to return and how to relate them. Defaults to `ContourRetrieval.External` — outermost
    *   only, which is what callers who ignore the hierarchy almost always mean.
    * @param approximation
    *   how each outline is compressed. `ContourApproximation.Simple` collapses straight runs to their
    *   endpoints, so an axis-aligned rectangle comes back as 4 points rather than its full pixel chain.
    * @return
    *   the contours, in OpenCV's order, as plain Scala data. Empty when the image is uniform.
    *
    * @throws IllegalArgumentException
    *   if the receiver Mat is empty.
    */
  def findContours(
      retrieval: ContourRetrieval = ContourRetrieval.External,
      approximation: ContourApproximation = ContourApproximation.Simple
  ): Seq[Contour] =
    decodeContours(mat, retrieval, approximation)(Contour.from)

/** The engine behind [[findContours]]: runs `Imgproc.findContours` and hands each native contour to `decode`
  * while it is still alive, so a caller that needs only a derived value (a bounding box) skips the copy to a
  * [[Contour]]. `decode` borrows each `MatOfPoint` and must not retain it.
  */
private[scalacv] def decodeContours[A](
    mat: Mat,
    retrieval: ContourRetrieval,
    approximation: ContourApproximation
)(decode: MatOfPoint => A): IndexedSeq[A] =
  Preconditions.requireNonEmpty("findContours", mat)

  // The hierarchy Mat is scoped through Managed: `use` releases it even when the native call or the copy
  // below throws. The found list is released on every path too, because its unit of work is not one
  // allocation but every MatOfPoint OpenCV managed to fill in before a failure — precisely when a leak goes
  // unnoticed. One release failure must not skip the contours still in the list.
  Managed.use(Mat()): hierarchy =>
    val found = ArrayList[MatOfPoint]()
    Cleanup.releasingEachAfter(found.asScala)(_.release()):
      Cv.orThrow("findContours")(
        Imgproc.findContours(mat, found, hierarchy, retrieval.cvValue, approximation.cvValue)
      )
      found.asScala.iterator.map(decode).toIndexedSeq
