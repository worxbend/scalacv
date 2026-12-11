package scalacv.vision

import scala.collection.mutable

import scalacv.*

/** A detected loop closure: the earlier keyframe this frame revisits, how many features matched, and a score
  * (matched features as a fraction of the current frame's).
  */
final case class LoopClosure(keyframe: Int, matches: Int, score: Double)

/** Loop-closure detection — recognising a place the camera has already been.
  *
  * This is the piece that turns drifting [[Odometry]] into something map-like: keep a keyframe's ORB
  * [[Features]] as you go, and when a new frame matches an *old* keyframe strongly, you have closed a loop —
  * the signal a SLAM back end uses to correct accumulated drift. (Doing that correction — re-optimising the
  * pose graph — is the back end itself, beyond OpenCV; this detects the opportunity.)
  *
  * It is appearance-based brute-force matching against every stored keyframe, which is fine for hundreds of
  * keyframes; a city-scale system would swap in a bag-of-words index, but the contract would be the same.
  *
  * Stateful and **caller-owned** — it holds a descriptor set per keyframe, so [[close]] it. Not thread-safe.
  *
  * ==Bounding memory==
  *
  * Each keyframe owns a native ORB descriptor Mat, so an unbounded run accumulates native memory. Pass
  * `maxKeyframes` to cap the number kept **live**: once exceeded, the oldest keyframes are evicted and their
  * descriptors freed. Only live keyframes take memory; an evicted one leaves nothing behind. A
  * [[LoopClosure.keyframe]] ID is never reassigned during a run; evicted IDs are no longer searchable. The
  * default is unbounded; a bounded detector trades old-place recall for a fixed memory ceiling.
  */
final class LoopDetector private (
    maxFeatures: Int,
    minMatches: Int,
    recentExclusion: Int,
    maxKeyframes: Int
) extends AutoCloseable:

  /** A stored keyframe: its stable ID and its owned descriptors. */
  private final case class Keyframe(id: Int, descriptors: Descriptors)

  /** A keyframe considered as a loop closure and how many cross-checked matches it shares with the frame. */
  private final case class Candidate(keyframe: Int, matches: Int)

  private val keyframes = mutable.ArrayDeque.empty[Keyframe]
  private var nextId = 0

  /** Stores a keyframe with a stable monotonic ID. Eviction does not renumber surviving IDs. After close,
    * this reusable store starts again at ID zero.
    *
    * @throws IllegalArgumentException
    *   if keyframe IDs are exhausted ([[close]] the detector to start again at zero), or `image` has 2
    *   channels (neither grey nor convertible to grey).
    * @throws CvError.NativeCall
    *   if ORB feature detection fails; the store is unchanged.
    */
  def addKeyframe(image: Image): Int =
    checkId()
    store(Features.detect(image, maxFeatures))

  private def checkId(): Unit =
    require(nextId < Int.MaxValue, "keyframe IDs exhausted; close the detector to start again at zero")

  private def store(current: Descriptors): Int =
    val id = nextId
    Cleanup.releasingOnFailure(current.close())(keyframes.append(Keyframe(id, current))): Unit
    nextId += 1
    while keyframes.size > maxKeyframes do keyframes.removeHead().descriptors.close()
    id

  /** Matches without storing the image, ignoring the most recent `recentExclusion` IDs.
    *
    * Returns `None` when the frame yields no features, when no stored keyframe is old enough to be eligible
    * (an empty store, or every keyframe within `recentExclusion`), or when the best keyframe has fewer than
    * `minMatches` matches.
    *
    * @throws IllegalArgumentException
    *   if `image` has 2 channels (neither grey nor convertible to grey).
    * @throws CvError.NativeCall
    *   if ORB feature detection or matching fails; the store is unchanged.
    */
  def detect(image: Image): Option[LoopClosure] =
    val current = Features.detect(image, maxFeatures)
    Cleanup.releasingAfter(current.close())(score(current))

  private def score(current: Descriptors): Option[LoopClosure] =
    if current.isEmpty then None
    else
      // maxByOption keeps the earliest keyframe on a tie; minMatches > 0, so a zero-match best never passes.
      // One matcher serves every keyframe of this call; maxByOption is strict, so it runs before the release.
      val best = Features.withMatchCounter(Features.DefaultMaxMatchDistance): count =>
        keyframes.iterator
          .takeWhile(_.id < nextId - recentExclusion)
          .map(kf => Candidate(kf.id, count(current, kf.descriptors)))
          .maxByOption(_.matches)
      best
        .filter(_.matches >= minMatches)
        .map(c => LoopClosure(c.keyframe, c.matches, c.matches.toDouble / math.max(1, current.size)))

  /** Detects then records a keyframe, extracting its owned descriptors only once. The result is what
    * [[detect]] would return before the keyframe is added.
    *
    * @throws IllegalArgumentException
    *   if keyframe IDs are exhausted ([[close]] the detector to start again at zero), or `image` has 2
    *   channels (neither grey nor convertible to grey).
    * @throws CvError.NativeCall
    *   if ORB feature detection or matching fails; the store is unchanged.
    */
  def process(image: Image): Option[LoopClosure] =
    checkId()
    val current = Features.detect(image, maxFeatures)
    val loop = Cleanup.releasingOnFailure(current.close())(score(current))
    store(current): Unit
    loop

  /** Number of live keyframes; never more than `maxKeyframes`. */
  def keyframeCount: Int = keyframes.size

  /** Releases the store and resets IDs. Idempotent; the detector remains reusable. */
  def close(): Unit =
    try Cleanup.releaseAll(keyframes)(_.descriptors.close())
    finally
      keyframes.clear()
      nextId = 0

object LoopDetector:

  /** Builds an empty, caller-owned loop detector; [[LoopDetector.close]] it when done.
    *
    * @param maxFeatures
    *   ORB features per keyframe.
    * @param minMatches
    *   how many feature matches count as the same place.
    * @param recentExclusion
    *   how many of the most recent keyframes to ignore (they are always similar to now).
    * @param maxKeyframes
    *   the most keyframes to keep live before evicting the oldest and freeing their descriptors. Defaults to
    *   unbounded; set it to cap native memory over a long run.
    * @throws IllegalArgumentException
    *   if `maxFeatures`, `minMatches` or `maxKeyframes` is not positive, or `recentExclusion` is negative.
    */
  def apply(
      maxFeatures: Int = 500,
      minMatches: Int = 20,
      recentExclusion: Int = 5,
      maxKeyframes: Int = Int.MaxValue
  ): LoopDetector =
    require(maxFeatures > 0, s"maxFeatures must be positive, got $maxFeatures")
    require(minMatches > 0, s"minMatches must be positive, got $minMatches")
    require(recentExclusion >= 0, s"recentExclusion cannot be negative, got $recentExclusion")
    require(maxKeyframes > 0, s"maxKeyframes must be positive, got $maxKeyframes")
    new LoopDetector(maxFeatures, minMatches, recentExclusion, maxKeyframes)
