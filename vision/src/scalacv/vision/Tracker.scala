package scalacv.vision

import org.opencv.core.Rect as CvRect
import org.opencv.tracking.{TrackerCSRT, TrackerKCF}
import org.opencv.video.{Tracker as CvTracker, TrackerMIL}

import scalacv.*

/* Native single-object tracking: model-free, appearance-based, follows one box across frames without
 * re-detecting. The motion model ([[Kalman]]) and the many-object tracker built on it ([[ObjectTracker]])
 * live in their own files.
 */

/** Which single-object tracking algorithm to run. All three ship in this OpenCV build.
  *
  *   - [[TrackerKind.Csrt]] — the accuracy pick: discriminative correlation filter with channel/spatial
  *     reliability. Slower, but it handles scale change and partial occlusion well.
  *   - [[TrackerKind.Kcf]] — the speed pick: kernelised correlation filter. Fast and steady, but it does not
  *     adapt its box to scale.
  *   - [[TrackerKind.Mil]] — multiple-instance learning. Robust to small appearance changes; no failure
  *     detection.
  */
enum TrackerKind:
  case Csrt, Kcf, Mil

/** A single-object tracker: told where an object is in one frame ([[init]]), it finds it in the next
  * ([[update]]) without re-detecting. This is *model-free* tracking — it learns the object's appearance from
  * the box you give it, so it works on anything, not just a class a detector knows.
  *
  * Owns a native tracker, so it is **caller-owned** — [[close]] it (or use `Using`). A tracker is stateful
  * and single-object; for many objects that come and go, use [[ObjectTracker]] instead. Stateful and **not
  * safe to share across threads**; give each thread its own, and do not close it while a call is in flight.
  *
  * {{{
  * Tracker.create(TrackerKind.Csrt) match
  *   case Left(error) => println(s"no CSRT tracker in this build: ${error.getMessage}")
  *   case Right(tracker) =>
  *     Using.resource(tracker): t =>
  *       t.init(firstFrame, box)
  *       for frame <- frames do
  *         t.update(frame).foreach: found =>
  *           // drawRect consumes its image, so draw on a copy and close it once written.
  *           Using.resource(frame.copy.drawRect(found)): drawn =>
  *             drawn.write("tracked.png").left.foreach(e => println(s"write failed: ${e.getMessage}"))
  * }}}
  */
final class Tracker private (private val handle: Managed[CvTracker], kind: TrackerKind) extends AutoCloseable:

  private var started = false

  /** The smallest box side MIL accepts: its native init hangs instead of failing on anything narrower or
    * shorter. A class member for the same reason as [[farEdgeFits]].
    */
  private val MinMilSide = 5

  /** `x + width` and `y + height` taken in `Long`, so a `Rect` with an `Int.MaxValue` extent — which the type
    * admits — cannot wrap to a negative far edge and pass as "inside". A member of the class, not the
    * companion: a companion-private helper called from here would compile to a mangled public accessor and
    * show up on the JVM-visible surface.
    */
  private def farEdgeFits(box: Rect): Boolean =
    box.x.toLong + box.width <= Int.MaxValue && box.y.toLong + box.height <= Int.MaxValue

  /** Starts tracking the object inside `box` in `image`. May be called again to re-seed on a fresh box.
    *
    * A box may extend past the image (the algorithms clip it, or MIL reports a `CvError.NativeCall`), but its
    * far edge must be representable: a `Rect` whose `x + width` or `y + height` overflows `Int` is rejected
    * here, because handed to native code it is a JVM crash (CSRT) rather than an error.
    *
    * A [[TrackerKind.Mil]] tracker also rejects a box narrower or shorter than 5 px here, because native MIL
    * hangs on one instead of reporting an error.
    *
    * @throws IllegalArgumentException
    *   if the far edge of `box` overflows `Int`, or this is a MIL tracker and `box` is narrower or shorter
    *   than 5 px.
    * @throws java.lang.IllegalStateException
    *   after [[close]].
    * @throws CvError.NativeCall
    *   if the native tracker rejects the frame or the box.
    */
  def init(image: Image, box: Rect): Unit =
    require(farEdgeFits(box), s"Tracker.init $box has a far edge beyond Int.MaxValue")
    require(
      kind != TrackerKind.Mil || (box.width >= MinMilSide && box.height >= MinMilSide),
      s"MIL needs a box at least ${MinMilSide}x$MinMilSide, got $box"
    )
    Cv.orThrow("Tracker.init")(handle.get.init(image.mat, box.toCv))
    started = true

  /** Locates the object in `image`. `None` when the tracker has lost it (CSRT and KCF report this; MIL always
    * returns a box). Must be preceded by [[init]].
    *
    * @throws IllegalArgumentException
    *   if [[init]] has not been called yet on an open tracker.
    * @throws java.lang.IllegalStateException
    *   after [[close]], whether or not [[init]] was called.
    * @throws CvError.NativeCall
    *   if the native tracker update fails.
    */
  def update(image: Image): Option[Rect] =
    // handle.get first: a closed tracker reports the documented IllegalStateException even if never started.
    val native = handle.get
    require(started, "call Tracker.init before update")
    val out = CvRect()
    Option.when(Cv.orThrow("Tracker.update")(native.update(image.mat, out)))(Rect.from(out))

  /** Releases the native tracker. Idempotent; later [[init]] and [[update]] calls throw. */
  def close(): Unit = handle.release()

object Tracker:

  private given Releasable[CvTracker] = Releasable.nativeHandle

  /** Builds a tracker of the given kind; `Left` when this OpenCV build lacks the algorithm. Free the tracker
    * when done.
    */
  def create(kind: TrackerKind): Either[CvError, Tracker] =
    val operation = s"creating a $kind tracker"
    internal.NativeFactory
      .create(operation, s"OpenCV returned no $kind tracker — this build may not include that algorithm")(
        newNative(kind)
      )
      .map(native => new Tracker(Managed(native), kind))

  private def newNative(kind: TrackerKind): CvTracker = kind match
    case TrackerKind.Csrt => TrackerCSRT.create()
    case TrackerKind.Kcf => TrackerKCF.create()
    case TrackerKind.Mil => TrackerMIL.create()
