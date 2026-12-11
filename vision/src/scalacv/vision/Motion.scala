package scalacv.vision

import java.util.concurrent.atomic.AtomicInteger

import org.opencv.core.{Core, Mat}
import org.opencv.video.{BackgroundSubtractorMOG2, Video as CvVideo}

import scalacv.*

/** What one frame of motion detection found — plain immutable data, valid after the frame is freed.
  *
  * @param moving
  *   `true` when [[ratio]] crosses the detector's `motionRatio` threshold.
  * @param ratio
  *   the fraction of the frame that changed, in `[0, 1]`.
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
  *     detector.detect(jpeg).foreach: motion =>
  *       if motion.moving then
  *         println(s"motion in ${motion.regionCount} region(s), ${(motion.ratio * 100).round}% of frame")
  * finally detector.close()
  * }}}
  *
  * Or drive it from a [[Camera]] — an ESP32 MJPEG endpoint opens like any other source:
  * {{{
  * Camera.usingFile("http://esp32-cam.local:81/stream") { cam =>
  *   cam.foreach(frame => if detector.detect(frame).moving then alert())
  * }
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
    *   for [[MotionDetector.frameDifference]], if the frame has 2 channels — it is neither grey nor
    *   convertible to grey.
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

  /** Forgets accumulated state, so the next frame is treated as a fresh baseline. */
  def reset(): Unit

  /** Releases native memory. Idempotent. After `close`, [[detect]] throws `IllegalStateException` rather than
    * quietly re-arming on a frame that nothing would ever release ([[MotionDetector.backgroundSubtraction]]'s
    * detector already did so, through its `Managed` model); [[reset]] stays legal.
    */
  def close(): Unit = ()

object MotionDetector:

  private given Releasable[BackgroundSubtractorMOG2] = Releasable.nativeHandle

  /** Frame-difference motion detection: each frame is compared to the previous one. The first frame reports
    * [[Motion.still]] and becomes the baseline.
    *
    * @param threshold
    *   per-pixel intensity delta (0–255) that counts as changed. Lower is more sensitive.
    * @param minArea
    *   moving blobs smaller than this many pixels are ignored — the noise gate.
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
    require(threshold >= 0 && threshold <= 255, s"threshold must be in [0, 255], got $threshold")
    require(minArea >= 0, s"minArea cannot be negative, got $minArea")
    require(blurRadius >= 0, s"blurRadius cannot be negative, got $blurRadius")
    Preconditions.requireKernelRadius("frameDifference", blurRadius, "blurRadius")
    require(motionRatio >= 0 && motionRatio <= 1, s"motionRatio must be in [0, 1], got $motionRatio")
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
    *   noise gate, as in [[frameDifference]].
    * @param motionRatio
    *   frame-fraction threshold for [[Motion.moving]].
    * @param learningRate
    *   how fast the model adapts; `-1` lets OpenCV choose automatically.
    * @throws IllegalArgumentException
    *   if `history` is below 1, `varThreshold` is not finite, `minArea` is negative, `motionRatio` is outside
    *   `[0, 1]`, or `learningRate` is not finite.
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
    require(minArea >= 0, s"minArea cannot be negative, got $minArea")
    require(motionRatio >= 0 && motionRatio <= 1, s"motionRatio must be in [0, 1], got $motionRatio")
    require(learningRate.isFinite, s"learningRate must be finite, got $learningRate")
    val rebuild = () => CvVideo.createBackgroundSubtractorMOG2(history, varThreshold, detectShadows)
    BgSubtract(Managed(rebuild()), rebuild, minArea, motionRatio, learningRate)

  /** What `detect` throws once its detector is closed. */
  private def closedDetector(): IllegalStateException =
    IllegalStateException(
      "this MotionDetector has been closed — detecting now would retain a frame no one releases. " +
        "Create a fresh detector."
    )

  /** A binary foreground mask (`CV_8UC1`, 0/255) → a [[Motion]]: change ratio plus the bounding boxes of the
    * blobs that survive `minArea`.
    */
  private def measure(mask: Mat, minArea: Int, motionRatio: Double): Motion =
    val changed = Core.countNonZero(mask)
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
    private val gate = new Object
    // detect holds the baseline outside `previous` for the duration of absdiff. close waits for that.
    private val diffInFlight = new AtomicInteger

    // Caller holds `gate`. The flag is not safe to read otherwise: close publishes it on this lock.
    private def rejectIfClosed(): Unit =
      if closed then throw closedDetector()

    def detect(image: Image): Motion =
      gate.synchronized(rejectIfClosed())
      val current = prepare(image.mat)
      // The baseline Mat detect is diffing, once it has been taken out of `previous`. None when this
      // call does not own one (first frame, or it was already released).
      var taken: Option[Managed[Mat]] = None
      var counted = false
      try
        val baseline = gate.synchronized:
          rejectIfClosed()
          diffInFlight.incrementAndGet(): Unit
          counted = true
          val prev = previous
          previous = None // close must not free this Mat while absdiff still reads it
          prev
        baseline match
          case None =>
            gate.synchronized:
              rejectIfClosed()
              previous = Some(current) // first frame becomes the baseline; kept, not released
            Motion.still
          case Some(prev) =>
            taken = Some(prev)
            // absdiff throws CvError.NativeCall when this frame's size or type differs from the baseline.
            val motion = difference(prev.get, current.get)
            // absdiff has returned. Drop ownership before releasing: Managed.release spends the handle even
            // when it throws, so the catch below must not reinstall it as the baseline.
            taken = None
            prev.release()
            gate.synchronized:
              if closed then current.release()
              else previous = Some(current) // this frame is the new baseline
            motion
      catch
        case e: Throwable =>
          taken match
            case Some(prev) =>
              gate.synchronized:
                if previous.isEmpty then previous = Some(prev)
                else prev.release()
            case None => ()
          // Free this frame unless it was just installed as the new baseline (the `None` branch above).
          if !previous.exists(_ eq current) then current.release()
          throw e
      finally
        if counted then
          gate.synchronized:
            if diffInFlight.decrementAndGet() == 0 then gate.notifyAll()

    /** FrameDiff's front end: grayscale plus optional blur. */
    private def prepare(mat: Mat): Managed[Mat] =
      require(
        mat.channels == 1 || mat.channels >= 3,
        s"motion detection needs a 1-channel or 3+-channel frame, got ${mat.channels} channels"
      )
      val side = Preconditions.kernelSide("frameDifference", blurRadius, "blurRadius").toDouble
      // gaussianBlur allocates its own destination and only borrows its receiver, so when the frame is
      // already grey and a blur follows, it is blurred directly — no defensive clone (the clone was freed
      // unused, ~40% of this per-frame front end). A clone is kept only for the already-grey, no-blur
      // case, where it is the ownership tax: the caller keeps `mat`, so we cannot hand back a view of it.
      (mat.channels >= 3, blurRadius > 0) match
        case (true, true) => mat.cvtColor(ColorConversion.BgrToGray).pipe(_.gaussianBlur(Size(side, side)))
        case (true, false) => mat.cvtColor(ColorConversion.BgrToGray)
        case (false, true) => mat.gaussianBlur(Size(side, side))
        case (false, false) => Managed(mat.clone())

    private def difference(baseline: Mat, frame: Mat): Motion =
      baseline
        .absdiff(frame)
        .use(diff => ChangeMask.use(diff, threshold)(merged => measure(merged, minArea, motionRatio)))

    def reset(): Unit = releaseBaseline()

    override def close(): Unit =
      gate.synchronized:
        closed = true
      releaseBaseline()

    // Free the installed baseline only after an in-flight detect has left absdiff.
    private def releaseBaseline(): Unit =
      val dropped =
        try
          gate.synchronized:
            while diffInFlight.get() > 0 do gate.wait()
            val pending = previous
            previous = None
            pending
        catch
          case interrupted: InterruptedException =>
            Thread.currentThread().interrupt()
            throw interrupted
      dropped.foreach(_.release())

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
    private val gate = new Object
    private val appliesInFlight = new AtomicInteger

    def detect(image: Image): Motion =
      val model = gate.synchronized:
        if closed then throw closedDetector()
        appliesInFlight.incrementAndGet(): Unit
        subtractor
      try
        Managed.use(Mat()): fgMask =>
          Cv.orThrow("BackgroundSubtractorMOG2.apply")(model.get.apply(image.mat, fgMask, learningRate))
          // MOG2 marks 0 = background, 255 = foreground, 127 = shadow; keep only strong foreground.
          fgMask
            .threshold(200, 255)
            .image
            .use: mask =>
              mask.morphology(MorphOp.Open, radius = 2).use(cleaned => measure(cleaned, minArea, motionRatio))
      finally
        gate.synchronized:
          if appliesInFlight.decrementAndGet() == 0 then gate.notifyAll()

    def reset(): Unit =
      // Build the replacement BEFORE releasing the old model: if the native factory throws, the
      // detector is left holding its previous (still valid) model rather than a spent handle.
      // The swap drops the old model before its release, and that release waits until apply returns.
      // A closed detector stays closed: reset is a no-op, and a model built while close raced it is freed.
      if !gate.synchronized(closed) then
        val fresh = Managed(rebuild())
        val replaced =
          try
            gate.synchronized:
              while appliesInFlight.get() > 0 do gate.wait()
              if closed then None
              else
                val current = subtractor
                subtractor = fresh
                Some(current)
          catch
            case interrupted: InterruptedException =>
              fresh.release()
              Thread.currentThread().interrupt()
              throw interrupted
        replaced match
          case Some(old) => old.release()
          case None => fresh.release()

    override def close(): Unit =
      val native =
        try
          gate.synchronized:
            closed = true
            while appliesInFlight.get() > 0 do gate.wait()
            if subtractor.isReleased then None
            else Some(subtractor.take())
        catch
          case interrupted: InterruptedException =>
            Thread.currentThread().interrupt()
            throw interrupted
      native.foreach(model => Releasable.nativeHandle[BackgroundSubtractorMOG2].release(model))
