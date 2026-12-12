package scalacv.vision

import org.opencv.core.{Core, Mat}
import org.opencv.video.{BackgroundSubtractorMOG2, Video as CvVideo}

import scalacv.*
import scalacv.vision.internal.InFlightGate

/** What one frame of motion detection found — plain immutable data, valid after the frame is freed.
  *
  * @param moving
  *   `true` when [[ratio]] crosses the detector's `motionRatio` threshold.
  * @param ratio
  *   the fraction of the frame covered by the change mask after its cleanup morphology (the merge dilation
  *   for frame differencing, the speckle opening for background subtraction), in `[0, 1]`.
  * @param regions
  *   bounding boxes of the moving blobs, **largest first**, already filtered by the detector's `minArea`.
  */
final case class Motion(moving: Boolean, ratio: Double, regions: Seq[Rect]):

  /** How many distinct moving regions were found. */
  def regionCount: Int = regions.size

  /** The largest moving region, if any. */
  def largest: Option[Rect] = regions.headOption

object Motion:

  /** No motion — the result for the very first frame, or a still scene. */
  val still: Motion = Motion(moving = false, ratio = 0.0, regions = Seq.empty)

/** Detects motion across a sequence of frames from a (usually static) camera.
  *
  * This is the piece for the classic surveillance / trail-cam / **ESP32-CAM** job: a fixed camera streaming
  * frames — often low frame-rate MJPEG, i.e. a run of independent JPEGs — where you want to know *when
  * something moved and where*, cheaply. Feed frames in order; the detector is **stateful** (it remembers the
  * previous frame or an adaptive background) and **not thread-safe**.
  *
  * {{{
  * import scalacv.*
  * import scalacv.vision.*
  * OpenCv.load()
  *
  * val detector = MotionDetector.frameDifference()
  * try
  *   for jpeg <- mjpegFrames do            // each an Array[Byte] straight off the stream
  *     detector.detect(jpeg) match
  *       case Right(motion) if motion.moving =>
  *         println(s"motion in ${motion.regionCount} region(s), ${(motion.ratio * 100).round}% of frame")
  *       case Right(_) => ()
  *       case Left(error) => println(s"skipped an undecodable frame: ${error.getMessage}")
  * finally detector.close()
  * }}}
  *
  * Or drive it from a [[Camera]] — an ESP32 MJPEG endpoint opens like any other source:
  * {{{
  * Using.resource(MotionDetector.frameDifference()): detector =>
  *   val streamed = Camera.usingFile("http://esp32-cam.local:81/stream"): cam =>
  *     cam.foreach(frame => if detector.detect(frame).moving then alert())
  *   streamed.left.foreach(error => println(s"stream failed: ${error.getMessage}"))
  * }}}
  *
  * Two strategies, both reached through the factories:
  *   - [[MotionDetector.frameDifference]] — compares each frame to the one before. Cheap and immediate; the
  *     right default for a static camera and low frame rates.
  *   - [[MotionDetector.backgroundSubtraction]] — an adaptive background model (OpenCV's MOG2). Heavier and
  *     needs a few frames to settle, but shrugs off gradual lighting changes and repetitive background
  *     motion.
  *
  * A detector holds native memory (a retained frame, or the background model), so it is `AutoCloseable`:
  * [[close]] it when done.
  *
  * This trait may be implemented by consumers (a detector over some other change model); within a minor
  * release line, any member added to it carries a default implementation, so such implementations keep
  * compiling.
  */
trait MotionDetector extends AutoCloseable:

  /** Feeds the next frame and reports what moved. The image is **borrowed** (read only), not consumed.
    *
    * @throws java.lang.IllegalStateException
    *   after [[close]].
    * @throws CvError.NativeCall
    *   if a native step fails. For [[MotionDetector.frameDifference]] that includes a frame whose size or
    *   type differs from the retained baseline; the baseline is kept, so a matching frame can follow.
    * @throws IllegalArgumentException
    *   for [[MotionDetector.frameDifference]], if the frame is not 8-bit, or has 2 channels — it is neither
    *   grey nor convertible to grey. Either way the frame is not installed as the baseline.
    */
  def detect(image: Image): Motion

  /** Decodes an encoded image (a JPEG straight off an MJPEG stream, a PNG, …) and detects motion in it — the
    * MJPEG-stream entry point. Undecodable bytes give a `Left`; a decoded frame behaves exactly like
    * `detect(image)`, including what it throws.
    */
  def detect(encoded: Array[Byte]): Either[CvError, Motion] =
    Image
      .decode(encoded)
      .map: image =>
        Cleanup.releasingAfter(image.close())(detect(image))

  /** Forgets accumulated state, so the next frame is treated as a fresh baseline.
    *
    * @throws CvError.NativeCall
    *   for [[MotionDetector.backgroundSubtraction]], if OpenCV cannot build the replacement model; the
    *   detector keeps its previous model.
    * @throws java.lang.InterruptedException
    *   if interrupted while waiting for an in-flight [[detect]] to finish; the interrupt flag is restored and
    *   the detector keeps its state.
    */
  def reset(): Unit

  /** Releases native memory. Idempotent. After `close`, [[detect]] throws `IllegalStateException` rather than
    * quietly re-arming on a frame that nothing would ever release; [[reset]] stays legal and is a no-op.
    */
  def close(): Unit = ()

object MotionDetector:

  private given Releasable[BackgroundSubtractorMOG2] = Releasable.nativeHandle

  /** The MOG2 mask level kept as foreground: MOG2 marks 0 = background, 127 = shadow, 255 = foreground, so a
    * cut between the last two keeps only strong foreground.
    */
  private inline val ForegroundCut = 200.0

  /** Radius, in pixels, of the morphological opening that drops speckle from the MOG2 mask. */
  private inline val NoiseOpenRadius = 2

  /** Frame-difference motion detection: each frame is compared to the previous one. The first frame reports
    * [[Motion.still]] and becomes the baseline.
    *
    * @param threshold
    *   per-pixel intensity delta (0–255) that counts as changed. Lower is more sensitive.
    * @param minArea
    *   moving blobs whose bounding box covers fewer than this many pixels are ignored — the noise gate.
    * @param blurRadius
    *   pre-blur applied before differencing, to suppress sensor noise; `0` disables it.
    * @param motionRatio
    *   the fraction of the frame that must change for [[Motion.moving]] to be `true`.
    * @throws IllegalArgumentException
    *   if `threshold` is outside `[0, 255]`, `minArea` or `blurRadius` is negative, `blurRadius` is too large
    *   for its kernel side to fit an `Int`, or `motionRatio` is outside `[0, 1]`.
    */
  def frameDifference(
      threshold: Int = 25,
      minArea: Int = 500,
      blurRadius: Int = 2,
      motionRatio: Double = 0.002
  ): MotionDetector =
    ChangeMask.requireThreshold(threshold)
    ChangeMask.requireMinArea(minArea)
    require(blurRadius >= 0, s"blurRadius cannot be negative, got $blurRadius")
    Preconditions.requireKernelRadius("frameDifference", blurRadius, "blurRadius")
    requireMotionRatio(motionRatio)
    FrameDiff(threshold, minArea, blurRadius, motionRatio)

  /** Background-subtraction motion detection using OpenCV's adaptive MOG2 model. Robust to slow lighting
    * changes; needs a few frames to warm up, during which it may over-report.
    *
    * @param history
    *   how many recent frames the background model blends over.
    * @param varThreshold
    *   Mahalanobis distance a pixel must exceed to be foreground. Higher is stricter.
    * @param detectShadows
    *   detect and drop cast shadows (they are marked, then removed here). Costs a little.
    * @param minArea
    *   moving blobs whose bounding box covers fewer than this many pixels are ignored — the noise gate, as in
    *   [[frameDifference]].
    * @param motionRatio
    *   frame-fraction threshold for [[Motion.moving]].
    * @param learningRate
    *   how fast the model adapts; `-1` lets OpenCV choose automatically.
    * @throws IllegalArgumentException
    *   if `history` is below 1, `varThreshold` is not finite, `minArea` is negative, `motionRatio` is outside
    *   `[0, 1]`, or `learningRate` is not finite.
    * @throws CvError.NativeCall
    *   if OpenCV cannot create the MOG2 model.
    */
  def backgroundSubtraction(
      history: Int = 200,
      varThreshold: Double = 16,
      detectShadows: Boolean = true,
      minArea: Int = 500,
      motionRatio: Double = 0.002,
      learningRate: Double = -1
  ): MotionDetector =
    require(history >= 1, s"history must be at least 1, got $history")
    require(varThreshold.isFinite, s"varThreshold must be finite, got $varThreshold")
    ChangeMask.requireMinArea(minArea)
    requireMotionRatio(motionRatio)
    require(learningRate.isFinite, s"learningRate must be finite, got $learningRate")
    val rebuild = () =>
      internal.NativeFactory.createOrThrow(
        "createBackgroundSubtractorMOG2",
        "OpenCV returned no background subtractor"
      )(CvVideo.createBackgroundSubtractorMOG2(history, varThreshold, detectShadows))
    BgSubtract(Managed(rebuild()), rebuild, minArea, motionRatio, learningRate)

  private def requireMotionRatio(motionRatio: Double): Unit =
    require(motionRatio >= 0 && motionRatio <= 1, s"motionRatio must be in [0, 1], got $motionRatio")

  /** What `detect` throws once its detector is closed. */
  private inline def closedDetector(): IllegalStateException =
    IllegalStateException(
      "this MotionDetector has been closed — detecting now would retain a frame no one releases. " +
        "Create a fresh detector."
    )

  /** Grayscale + optional blur — the front end of frame differencing. */
  private def prepare(mat: Mat, blurRadius: Int): Managed[Mat] =
    val blurKernel = Preconditions.squareKernel("frameDifference", blurRadius, "blurRadius")
    // gaussianBlur allocates its own destination and only borrows its receiver, so a grey frame is blurred
    // through withGrayscale's borrowed view, without a defensive clone. Without a blur, grayscale clones
    // an already-grey frame: the caller keeps `mat`, so a view of it cannot be handed back.
    if blurRadius > 0 then Mats.withGrayscale(mat)(_.gaussianBlur(blurKernel)) else Mats.grayscale(mat)

  /** A binary foreground mask (`CV_8UC1`, 0/255) → a [[Motion]]: change ratio plus the bounding boxes of the
    * blobs that survive `minArea`.
    */
  private def measure(mask: Mat, minArea: Int, motionRatio: Double): Motion =
    val changed = Cv.orThrow("countNonZero")(Core.countNonZero(mask))
    val total = mask.total()
    val ratio = if total == 0 then 0.0 else changed.toDouble / total
    Motion(ratio >= motionRatio, ratio, Mats.blobs(mask, minArea))

  private final class FrameDiff(threshold: Int, minArea: Int, blurRadius: Int, motionRatio: Double)
      extends MotionDetector:

    // The previous frame, grayscale and blurred. Retained between calls; one Mat, replaced each frame.
    private var previous: Option[Managed[Mat]] = None

    // Without this flag a closed detector re-armed on the next frame: `previous` was empty again, so `detect`
    // installed the frame as a new baseline — a full-frame Mat retained until GC, exactly the leak `close`
    // exists to prevent.
    private var closed = false
    // detect holds the baseline outside `previous` for the duration of absdiff. close waits for that.
    private val gate = InFlightGate()

    // Caller holds `gate`. The flag is not safe to read otherwise: close publishes it on this lock.
    private def rejectIfClosed(): Unit =
      if closed then throw closedDetector()

    def detect(image: Image): Motion = detectOpen(image)

    private def detectOpen(image: Image): Motion =
      gate.locked(rejectIfClosed())
      ChangeMask.requireEightBit(image.mat, "the frame")
      val current = prepare(image.mat, blurRadius)
      // Every path that installs `current` as the baseline returns any displaced baseline to release *outside*
      // `releasingOnFailure(current.release())`: once `current` is installed in `previous`, a failure while
      // releasing the displaced baseline must not release `current` and poison `previous`.
      val (motion, displaced) = Cleanup.releasingOnFailure(current.release()):
        val baseline = takeBaseline()
        try
          baseline match
            case None => (Motion.still, installFirstBaseline(current))
            case Some(prev) => compare(prev, current)
        finally gate.exit()
      displaced.foreach(_.release())
      motion

    /** Counts this call in and takes the baseline out of `previous`, so close cannot free it while absdiff
      * still reads it. `None` on the first frame.
      */
    private def takeBaseline(): Option[Managed[Mat]] =
      gate.enter:
        rejectIfClosed()
        val prev = previous
        previous = None
        prev

    /** The first frame becomes the baseline; kept, not released. Any baseline another call installed
      * meanwhile is returned so the caller releases it outside the lock and outside `current`'s rollback
      * scope.
      */
    private def installFirstBaseline(current: Managed[Mat]): Option[Managed[Mat]] =
      gate.locked:
        rejectIfClosed()
        val installed = previous
        previous = Some(current)
        installed

    /** Diffs `current` against the taken baseline, then makes `current` the new baseline. On failure the
      * baseline is put back first.
      */
    private def compare(prev: Managed[Mat], current: Managed[Mat]): (Motion, Option[Managed[Mat]]) =
      // absdiff throws CvError.NativeCall when this frame's size or type differs from the baseline.
      val motion = Cleanup.releasingOnFailure(restoreBaseline(prev))(difference(prev.get, current.get))
      // absdiff has returned. Managed.release spends the handle even when it throws, so a failure from here
      // on must not reinstall it as the baseline.
      prev.release()
      (motion, installBaseline(current))

    /** Puts a taken baseline back, unless another frame was installed meanwhile. Releases any unneeded
      * baseline outside the lock.
      */
    private def restoreBaseline(prev: Managed[Mat]): Unit =
      val toRelease = gate.locked:
        if previous.isEmpty then
          previous = Some(prev)
          None
        else Some(prev)
      toRelease.foreach(_.release())

    /** This frame is the new baseline — or, once closed, nobody would release it, so it is returned for
      * release. A baseline another call installed meanwhile is returned for release too.
      */
    private def installBaseline(current: Managed[Mat]): Option[Managed[Mat]] =
      gate.locked:
        if closed then Some(current)
        else
          val installed = previous
          previous = Some(current)
          installed

    // `prepare` lives on the companion object so v0.4.x binary compatibility is preserved.

    private def difference(baseline: Mat, frame: Mat): Motion =
      baseline
        .absdiff(frame)
        .use(diff => ChangeMask.use(diff, threshold)(merged => measure(merged, minArea, motionRatio)))

    // Both free the installed baseline only after an in-flight detect has left absdiff.
    def reset(): Unit = gate.drain(detachBaseline()).foreach(_.release())

    // An interrupt must not strand the baseline, so close keeps waiting through it.
    override def close(): Unit =
      gate.locked:
        closed = true
      gate.drainUninterruptibly(detachBaseline()).foreach(_.release())

    // Caller holds `gate`, drained.
    private def detachBaseline(): Option[Managed[Mat]] =
      val pending = previous
      previous = None
      pending

  private final class BgSubtract(
      initial: Managed[BackgroundSubtractorMOG2],
      rebuild: () => BackgroundSubtractorMOG2,
      minArea: Int,
      motionRatio: Double,
      learningRate: Double
  ) extends MotionDetector:

    // The live model; replaced wholesale by `reset`. Rebuilding is the only meaningful reset MOG2 has —
    // it exposes no clear/reset of its own.
    private var subtractor: Managed[BackgroundSubtractorMOG2] = initial
    // Without this flag `reset` after `close` built a fresh MOG2 and re-armed the detector, so the model
    // it installed was never released. Read and written only under `gate`.
    private var closed = false
    private val gate = InFlightGate()

    private def enterModel(): Managed[BackgroundSubtractorMOG2] =
      gate.enter:
        if closed then throw closedDetector()
        subtractor

    def detect(image: Image): Motion =
      val model = enterModel()
      try
        Managed.use(Mat()): fgMask =>
          Cv.orThrow("BackgroundSubtractorMOG2.apply")(model.get.apply(image.mat, fgMask, learningRate))
          fgMask
            .threshold(ForegroundCut, 255)
            .image
            .use: mask =>
              mask
                .morphology(MorphOp.Open, radius = NoiseOpenRadius)
                .use(cleaned => measure(cleaned, minArea, motionRatio))
      finally gate.exit()

    def reset(): Unit =
      // Build the replacement BEFORE releasing the old model: if the native factory throws, the
      // detector is left holding its previous (still valid) model rather than a spent handle.
      // The swap drops the old model before its release, and that release waits until apply returns.
      // A closed detector stays closed: reset is a no-op, and a model built while close raced it is freed.
      if !gate.locked(closed) then
        val fresh = Managed(rebuild())
        val replaced =
          Cleanup.releasingOnFailure(fresh.release()):
            gate.drain:
              if closed then None
              else
                val current = subtractor
                subtractor = fresh
                Some(current)
        replaced match
          case Some(old) => old.release()
          case None => fresh.release()

    override def close(): Unit =
      gate.locked:
        closed = true
      // Managed.release is idempotent, so a second close is a no-op. The wait outlasts an interrupt, so it
      // cannot strand the model.
      val model = gate.drainUninterruptibly(subtractor)
      model.release()
