package scalacv.vision

import scalacv.*

/** A running visual-odometry pipeline: feed frames in order, get the camera's motion each step.
  *
  * This is the front-end **loop** of visual SLAM, composing the per-frame primitives: it keeps the previous
  * frame and its tracked points, follows them into each new frame with [[OpticalFlow]], and estimates the
  * step's motion with [[VisualOdometry]]. Chaining the steps is dead-reckoning — it drifts, and correcting
  * that drift (loop closure, global optimisation) is the SLAM back end, beyond OpenCV.
  *
  * Monocular, so each step's translation is a **unit direction** (scale is unobservable from one camera). The
  * pipeline retains a frame's worth of native memory between calls, so it is `AutoCloseable` — [[close]] it.
  *
  * {{{
  * val odometry = Odometry.monocular(Intrinsics(fx = 500, fy = 500, cx = 320, cy = 240))
  * try camera.foreach(frame => odometry.update(frame).foreach(step => track(step)))
  * finally odometry.close()
  * }}}
  *
  * Not thread-safe: feed one frame at a time.
  */
final class Odometry private (intrinsics: Intrinsics) extends AutoCloseable:

  private var previous: Option[Image] = None
  private var previousPoints: Seq[Point] = Seq.empty
  private var frames = 0

  // Without this flag a closed pipeline re-armed on the next frame: `previous` was empty again, so `update`
  // copied the frame as a new reference — a full-frame Image retained until GC, the leak `close` exists to
  // prevent.
  private var closed = false

  /** Feeds the next frame and returns the camera's motion since the previous one. `None` on the very first
    * frame (it becomes the reference) and whenever too few points survive to estimate a motion.
    *
    * A closed pipeline must not quietly start retaining frames again.
    *
    * @throws java.lang.IllegalStateException
    *   after [[close]].
    * @throws IllegalArgumentException
    *   if `frame` has 2 channels (neither grey nor convertible to grey).
    * @throws CvError.NativeCall
    *   if a native tracking or feature-detection step fails; the pipeline keeps its previous reference.
    */
  def update(frame: Image): Option[CameraMotion] =
    if closed then
      throw IllegalStateException(
        "this Odometry has been closed — updating now would retain a frame no one releases. " +
          "Create a fresh pipeline."
      )
    val step =
      previous match
        case None =>
          // Build both new fields before touching either, so a throw leaves the (empty) state consistent.
          val (baseline, points) = snapshot(frame)
          previous = Some(baseline)
          previousPoints = points
          None
        case Some(prev) => advance(prev, frame)
    // Counted only here, after every throwing call has returned: a frame whose update fails part-way was
    // never processed, and inflating the counter would make `framesProcessed` lie about the pipeline's
    // throughput.
    frames += 1
    step

  /** How many frames have been successfully processed so far — an update that throws is not counted. */
  def framesProcessed: Int = frames

  /** One step past the first frame: tracks `previousPoints` from `prev` into `frame`, estimates the motion,
    * and installs `frame`'s grey copy and fresh features as the next baseline.
    */
  private def advance(prev: Image, frame: Image): Option[CameraMotion] =
    // The frame is converted to grey once and that grey Mat serves tracking, re-seeding and, as the
    // next baseline, the following step. A throw before the swap releases it.
    val gray = greyBaseline(frame)
    val (motion, points) = Cleanup.releasingOnFailure(gray.close()):
      val tracked = OpticalFlow.trackGray(prev.mat, gray.mat, previousPoints).filter(_.found)
      val estimated =
        if tracked.size >= Odometry.MinTrackedPoints then
          VisualOdometry.estimate(tracked.map(_.from), tracked.map(_.to), intrinsics)
        else None
      (estimated, OpticalFlow.goodFeaturesGray(gray.mat))
    // Swap the new baseline in as a pair (prev still valid, no field mutated until here), and only then
    // close the old frame, so a throwing close cannot leave `previous` on a spent handle.
    previous = Some(gray)
    previousPoints = points
    prev.close()
    motion

  /** A fresh baseline: an owned grey copy of `frame` and its good features. Releases the copy if feature
    * detection throws, so a failure allocates nothing.
    */
  private def snapshot(frame: Image): (Image, Seq[Point]) =
    val gray = greyBaseline(frame)
    val points = Cleanup.releasingOnFailure(gray.close())(OpticalFlow.goodFeaturesGray(gray.mat))
    (gray, points)

  /** The owned grey frame the pipeline retains: tracking and seeding only ever read the grey image. */
  private def greyBaseline(frame: Image): Image = Image.wrap(Mats.grayscale(frame.mat))

  /** Releases the retained frame. Idempotent. After `close`, [[update]] throws `IllegalStateException`
    * instead of installing a new reference frame that nothing would release.
    */
  def close(): Unit =
    closed = true
    val retained = previous
    previous = None
    previousPoints = Seq.empty
    retained.foreach(_.close())

object Odometry:

  // VisualOdometry needs five correspondences; below eight, outliers leave too little support to trust
  // a step.
  private inline val MinTrackedPoints = 8

  /** A monocular odometry pipeline for a camera with the given pinhole [[Intrinsics]]. */
  def monocular(intrinsics: Intrinsics): Odometry = new Odometry(intrinsics)
