package scalacv

import scala.jdk.CollectionConverters.ListHasAsScala

import org.opencv.core.{Mat, MatOfInt, MatOfPoint, MatOfPoint2f}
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
  * every measurement except [[convexHull]] honours them.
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
    */
  lazy val boundingRect: Rect =
    if isEmpty then Rect(0, 0, 0, 0)
    else withPoint2fMat(m => Rect.from(Cv.orThrow("boundingRect")(Imgproc.boundingRect(m))))

  /** Enclosed area in pixels, via the shoelace formula (`Imgproc.contourArea`).
    *
    * Not the same number as the pixel count of the filled shape, and not the same as `boundingRect.area`:
    * area is measured between the *centres* of the boundary pixels, so a filled 100x50 rectangle drawn into a
    * Mat reports 99 x 49 = 4851. Always non-negative — the signed variant is deliberately not exposed, since
    * its sign reports point ordering rather than anything about the shape.
    */
  lazy val area: Double =
    if isEmpty then 0.0
    else withPoint2fMat(m => Cv.orThrow("contourArea")(Imgproc.contourArea(m)))

  /** Closed perimeter (`Imgproc.arcLength` with `closed = true`).
    *
    * Closed is the only sensible default for something `findContours` produced: those are always closed
    * curves, and asking for the open length of one silently drops the final edge.
    */
  lazy val perimeter: Double =
    if isEmpty then 0.0
    else withPoint2fMat(m => Cv.orThrow("arcLength")(Imgproc.arcLength(m, true)))

  /** The centroid (centre of mass) from image moments, or `None` where it is undefined: an empty contour, or
    * a zero-area one (`m00 == 0` — a single point or a collinear run) where the division would be by zero.
    * `Moments` is plain data (public `double` fields, no native handle), so nothing to free here.
    */
  lazy val centroid: Option[Point] =
    if isEmpty then None
    else
      withPoint2fMat: m =>
        val mo = Cv.orThrow("moments")(Imgproc.moments(m))
        if mo.m00 == 0.0 then None
        else Some(Point(mo.m10 / mo.m00, mo.m01 / mo.m00))

  /** The convex hull as a new [[Contour]] — the tightest convex outline enclosing these points. `convexHull`
    * returns indices into this contour, which are mapped back to the original points (so the hull's vertices
    * are exactly points of this contour, not re-derived). The Java binding takes only an integer
    * `MatOfPoint`, so the vertex selection runs on coordinates truncated toward zero; a hand-built contour
    * with fractional points can therefore keep or drop a vertex that the exact geometry would not.
    */
  lazy val convexHull: Contour =
    if isEmpty then this
    else
      withPointMat: m =>
        Managed(MatOfInt()).use: idx =>
          Cv.orThrow("convexHull")(Imgproc.convexHull(m, idx))
          Contour(idx.toArray.iterator.map(i => points(i)).toIndexedSeq)

  /** Ramer–Douglas–Peucker simplification: fewer vertices, none more than `epsilon` pixels off the original
    * outline. `epsilon` is usually a small fraction of the [[perimeter]] — `contour.approx(0.02 * perimeter)`
    * turns a noisy quadrilateral back into four corners. `closed` treats the outline as a closed curve, the
    * right default for a `findContours` result.
    */
  def approx(epsilon: Double, closed: Boolean = true): Contour =
    require(epsilon >= 0, s"approx epsilon cannot be negative, got $epsilon")
    if isEmpty then this
    else
      withPoint2fMat: src =>
        Managed(MatOfPoint2f()).use: dst =>
          Cv.orThrow("approxPolyDP")(Imgproc.approxPolyDP(src, dst, epsilon, closed))
          Contour(dst.toArray.toIndexedSeq.map(Point.from))

  /** The points converted to OpenCV's own type, once. Shared by every metric so reading two or three off the
    * same contour does not re-materialise the conversion each time. Lazy, so a `Contour` a caller never
    * measures never pays for it. The native Mats below still cannot be shared — each owns a handle that must
    * be released — but the point conversion feeding them can.
    */
  private lazy val cvPoints: Seq[org.opencv.core.Point] = points.map(_.toCv)

  /** Materialises the points as a native integer `MatOfPoint` for the duration of `f`, then frees it. Only
    * for the one call whose Java binding accepts nothing else ([[convexHull]]): the copy truncates every
    * coordinate toward zero.
    */
  private def withPointMat[A](f: MatOfPoint => A): A =
    Managed(fillNative(MatOfPoint())(m => m.fromArray(cvPoints*))).use(f)

  /** Materialises the points as a native float `MatOfPoint2f` for the duration of `f`, then frees it. The
    * measuring path: a hand-built contour's fractional coordinates survive, where the integer copy would
    * truncate them, and a `findContours` result measures exactly as before since its points are whole.
    */
  private def withPoint2fMat[A](f: MatOfPoint2f => A): A =
    Managed(fillNative(MatOfPoint2f())(m => m.fromArray(cvPoints*))).use(f)

  /** Empty-allocates, then copies. The varargs constructors call `create` before the copy, so a throw after
    * that never reaches `Managed`.
    */
  private def fillNative[M <: Mat](empty: M)(fill: M => Unit): M =
    Cleanup.releasingOnFailure(empty.release()):
      fill(empty)
      empty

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
    Contour(m.toArray.toIndexedSeq.map(Point.from))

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
    *   which contours to return and how to relate them. Defaults to [[ContourRetrieval.External]] — outermost
    *   only, which is what callers who ignore the hierarchy almost always mean.
    * @param approximation
    *   how each outline is compressed. [[ContourApproximation.Simple]] collapses straight runs to their
    *   endpoints, so an axis-aligned rectangle comes back as 4 points rather than its full pixel chain.
    * @return
    *   the contours, in OpenCV's order, as plain Scala data. Empty when the image is uniform.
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

  // The hierarchy Mat is scoped through Managed, which is exactly the allocate-run-release shape this
  // used to hand-roll: `use` releases it even when the native call or the copy below throws. The
  // found-list cleanup stays a `finally`, because its unit of work is not one allocation but every
  // MatOfPoint OpenCV managed to fill in before a failure — there is no single value for a scope to own.
  Managed.use(Mat()): hierarchy =>
    val found = java.util.ArrayList[MatOfPoint]()
    var original: Option[Throwable] = None
    try
      Cv.orThrow("findContours")(
        Imgproc.findContours(mat, found, hierarchy, retrieval.cvValue, approximation.cvValue)
      )
      found.asScala.iterator.map(decode).toIndexedSeq
    catch
      case thrown: Throwable =>
        original = Some(thrown)
        throw thrown
    finally
      // In the finally block, not after the map: if findContours or the copy throws, OpenCV has
      // still allocated whatever it managed to fill in, and that is precisely when a leak goes
      // unnoticed. One release failure must not skip the contours still in the list. Failures are ranked
      // by `Cleanup.preferFailure`; a winner other than the in-flight exception replaces it.
      Cleanup
        .releaseEach(found.asScala, original)(_.release())
        .filterNot(winner => original.exists(_ eq winner))
        .foreach(winner => throw winner)
