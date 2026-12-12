package scalacv.vision

import scala.collection.mutable

import scalacv.*
import scalacv.vision.internal.InFlightGate

/* Tracking-by-detection: turns a per-frame stream of detections into tracks with stable identities (the
 * "SORT-lite" pattern), one [[Kalman]] filter per live track. The single-object appearance tracker lives in
 * Tracker.scala, the filter itself in Kalman.scala.
 */

/** One tracked object as reported by [[ObjectTracker.update]]: a stable [[id]] that persists across frames,
  * the current [[box]], and how long the track has lived.
  *
  * @param id
  *   the track's identity, unique within its tracker and stable across frames. A tracker issues at most
  *   `Int.MaxValue` of them; [[ObjectTracker.update]] throws rather than wrap one.
  * @param box
  *   the box of the detection matched to this track this frame.
  * @param hits
  *   how many detections have been matched to this track, counting the one that spawned it.
  * @param age
  *   how many updates the track has been through since it spawned; `0` on the frame it spawned.
  */
final case class ObjectTrack(id: Int, box: Rect, hits: Int, age: Int)

/** Tracking-by-detection: turns a per-frame stream of *detections* (from any detector — faces, motion boxes,
  * a DNN) into *tracks* with stable identities. This is the "SORT-lite" pattern — the piece that lets you say
  * "person #3" frame after frame, or count how many distinct objects have passed.
  *
  * Each frame it [[ObjectTracker.update]]s: every live track is advanced by its own [[Kalman]] filter,
  * detections are matched to tracks by bounding-box overlap (IoU, greedily best-first), matched tracks are
  * corrected toward their detection, unmatched detections spawn new tracks, and tracks unseen for `maxAge`
  * frames are retired. Stateful and caller-owned — [[close]] it to free the per-track filters.
  *
  * It is detector-agnostic by design: it never looks at the image, only at the boxes, so it composes with
  * whatever produced them.
  *
  * Build one with [[ObjectTracker.create]] and [[close]] it when done, the same shape as [[Tracker.create]]
  * and [[Kalman.point]]. Like those, it is **stateful and not safe to share across threads** — [[update]]
  * mutates the live-track buffer — so keep the detect-and-track loop on one thread, or serialise access.
  */
final class ObjectTracker private (
    iouThreshold: Double,
    maxAge: Int,
    minHits: Int
) extends AutoCloseable:

  private final class Trk(
      val id: Int,
      val kalman: Kalman,
      var size: (Int, Int),
      var box: Rect,
      var hits: Int,
      var age: Int,
      var timeSinceUpdate: Int
  )

  private val tracks = mutable.ArrayBuffer.empty[Trk]
  // Counts updates that passed the closed check. close waits until such a call has left predict and
  // correct (and the rest of the update) before freeing filters, and does not hold this lock
  // across those native calls.
  private val gate = InFlightGate()
  @volatile private var nextId = 0
  // No Managed handle wraps this class (unlike Tracker and Kalman, whose handle.get throws after release),
  // so the closed state needs its own flag: without it, update after close would happily spawn tracks and
  // allocate fresh native KalmanFilters on a dead object — a native leak, not a crash.
  private var closed = false

  /** How many distinct objects have ever been tracked — a running unique count, equal to the number of track
    * ids issued so far.
    */
  def count: Int = nextId

  /** Advances every track, associates `detections` to them, and returns the tracks confirmed this frame (seen
    * at least `minHits` times and matched to a detection this frame), each with its stable id.
    *
    * An update is not atomic. If it throws, the frame is partly applied: tracks already predicted, corrected
    * or spawned keep those changes, and stale tracks are not retired this frame. Every native filter stays
    * owned by the tracker and is freed by [[close]]; the tracker stays usable for the next frame.
    *
    * @throws IllegalArgumentException
    *   if a new track is needed after `Int.MaxValue` ids were issued; create a fresh tracker instead.
    * @throws java.lang.IllegalStateException
    *   after [[close]].
    * @throws CvError.NativeCall
    *   if a per-track Kalman filter fails to be created, predict or correct.
    */
  def update(detections: Seq[Rect]): Seq[ObjectTrack] =
    gate.enter:
      if closed then
        throw IllegalStateException(
          "this ObjectTracker has already been closed — updating it now would spawn tracks and allocate " +
            "native KalmanFilters on a dead object (a native leak). Create a fresh tracker instead."
        )
    try
      // Indexed once: a caller's `Seq` may be a `List`, and association reads detections by position.
      val dets = detections.toIndexedSeq
      predictTracks()

      val matched = greedyMatch(dets)
      val matchedDets = matched.values.toSet

      correctMatches(matched, dets)

      spawnUnmatched(dets, matchedDets)

      retireStaleTracks()

      confirmedTracks
    finally gate.exit()

  private def predictTracks(): Unit =
    tracks.foreach: t =>
      val c = t.kalman.predict()
      t.box = ObjectTracker.centeredRect(c, t.size)
      t.age += 1
      t.timeSinceUpdate += 1

  private def correctMatches(matched: Map[Int, Int], detections: IndexedSeq[Rect]): Unit =
    matched.foreach: (ti, di) =>
      val det = detections(di)
      val t = tracks(ti)
      t.kalman.correct(ObjectTracker.center(det)): Unit
      t.size = (det.width, det.height)
      t.box = det
      t.hits += 1
      t.timeSinceUpdate = 0

  private def spawnUnmatched(detections: IndexedSeq[Rect], matchedDets: Set[Int]): Unit =
    detections.indices
      .filterNot(matchedDets)
      .foreach: di =>
        val det = detections(di)
        require(nextId < Int.MaxValue, "track IDs exhausted; create a fresh ObjectTracker")
        tracks += Trk(
          id = nextId,
          kalman = Kalman.point(ObjectTracker.center(det)),
          size = (det.width, det.height),
          box = det,
          hits = 1,
          age = 0,
          timeSinceUpdate = 0
        )
        nextId += 1

  private def retireStaleTracks(): Unit =
    val dead = tracks.filter(_.timeSinceUpdate > maxAge)
    tracks.filterInPlace(_.timeSinceUpdate <= maxAge)
    Cleanup.releaseAll(dead)(_.kalman.close())

  private def confirmedTracks: Seq[ObjectTrack] =
    tracks.iterator
      .filter(t => t.hits >= minHits && t.timeSinceUpdate == 0)
      .map(t => ObjectTrack(t.id, t.box, t.hits, t.age))
      .toSeq

  /** Greedy IoU association: track index → detection index, each used at most once. */
  private def greedyMatch(detections: IndexedSeq[Rect]): Map[Int, Int] =
    val candidates =
      for
        ti <- tracks.indices
        di <- detections.indices
        iou = ObjectTracker.iou(tracks(ti).box, detections(di))
        if iou > 0 && iou >= iouThreshold
      yield ObjectTracker.Candidate(iou, ti, di)
    val (matched, _) =
      candidates
        .sortBy(candidate => -candidate.iou)
        .foldLeft((Map.empty[Int, Int], Set.empty[Int])):
          case ((matched, usedDets), ObjectTracker.Candidate(_, ti, di)) =>
            if matched.contains(ti) || usedDets(di) then (matched, usedDets)
            else (matched.updated(ti, di), usedDets + di)
    matched

  /** Frees every per-track Kalman filter. Idempotent: on a second call the buffer is already empty, so there
    * is nothing left to free.
    */
  def close(): Unit =
    // Publish closed and detach the buffer before any kalman.close(). The wait observes updates that
    // already entered predict or correct; those native calls do not run under this lock.
    gate.locked:
      closed = true
    val detached =
      // Outlasts an interrupt: giving up here would strand every filter.
      gate.drainUninterruptibly:
        val retiring = tracks.toList
        tracks.clear()
        retiring
    Cleanup.releaseAll(detached)(_.kalman.close())

object ObjectTracker:

  /** Builds a tracking-by-detection tracker. Free it with [[ObjectTracker.close]] (or `Using`) so the
    * per-track [[Kalman]] filters are released.
    *
    * @param iouThreshold
    *   the minimum bounding-box overlap for a detection to be associated with an existing track. Some overlap
    *   is always required: at `0`, boxes that do not touch are never associated.
    * @param maxAge
    *   how many frames a track may go unseen before it is retired.
    * @param minHits
    *   how many times a track must be matched before it is reported as confirmed.
    * @throws IllegalArgumentException
    *   if `iouThreshold` is outside `[0, 1]`, `maxAge` is negative, or `minHits` is below 1.
    */
  def create(iouThreshold: Double = 0.3, maxAge: Int = 5, minHits: Int = 1): ObjectTracker =
    require(iouThreshold >= 0 && iouThreshold <= 1, s"iouThreshold must be in [0, 1], got $iouThreshold")
    require(maxAge >= 0, s"maxAge cannot be negative, got $maxAge")
    // minHits 0 or less would confirm a track on the very frame it spawns — before any hit — which defeats
    // the confirmation threshold the parameter exists to be. That is a caller mistake, so reject it here
    // rather than let `hits >= minHits` quietly pass for every fresh track.
    require(minHits >= 1, s"minHits must be at least 1, got $minHits")
    new ObjectTracker(iouThreshold, maxAge, minHits)

  /** A track-detection pairing whose overlap clears the threshold, ranked by `iou` during association. */
  private final case class Candidate(iou: Double, track: Int, detection: Int)

  private def center(r: Rect): Point = Point(r.x + r.width / 2.0, r.y + r.height / 2.0)

  private def centeredRect(c: Point, size: (Int, Int)): Rect =
    def clampInt(v: Long): Int = math.max(Int.MinValue.toLong, math.min(Int.MaxValue.toLong, v)).toInt
    Rect(
      clampInt(math.round(c.x - size._1 / 2.0)),
      clampInt(math.round(c.y - size._2 / 2.0)),
      size._1,
      size._2
    )

  /** Intersection-over-union of two boxes: 0 when disjoint, 1 when identical. */
  private[scalacv] def iou(a: Rect, b: Rect): Double =
    val inter = a.intersect(b).fold(0.0)(_.area.toDouble)
    val union = a.area.toDouble + b.area - inter
    if union <= 0 then 0.0 else inter / union

/** The track overlay on [[Image]] — an extension method so it lives beside the tracker types.
  * `import scalacv.vision.*` gives `image.drawTracks(tracks)`.
  */
extension (img: Image)

  /** Annotates [[ObjectTrack]]s: a box and an `#id` label per track — the one-call "show me what the tracker
    * is following". Consumes this image and returns the annotated one; a failure while drawing releases it.
    */
  def drawTracks(tracks: Seq[ObjectTrack], color: Scalar = Scalar.Green): Image =
    img.paint: m =>
      tracks.foreach: t =>
        m.drawRect(t.box, color)
        val label = Point(t.box.x.toDouble, t.box.y.toDouble - internal.Overlay.LabelLift)
        m.drawText(s"#${t.id}", label, color, scale = internal.Overlay.LabelScale)
