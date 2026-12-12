package scalacv

import java.nio.file.Path

import scala.util.Using

import org.opencv.core.CvType
import org.opencv.videoio.VideoCapture

/* High-level video capture — reading a camera or a video file as owned [[Image]]s. The writer side lives in
 * Recorder.scala and the codec enum in Codec.scala; this file keeps only the capture concern and its scoped
 * combinators.
 */

/** High-level video capture — a camera or a video file, walked as owned [[Image]]s.
  *
  * `Camera` is the high-level counterpart to [[Video]]. Where `Video.frames` hands you one reused, borrowed
  * `Mat` for zero-copy speed, `Camera` hands you a fresh **owned** `Image` per frame — one you can transform,
  * detect on, annotate, or keep, on the same terms as any other `Image`. The price is one frame copy per
  * iteration; when that matters, drop to `Video.frames` on the borrowed [[capture]].
  *
  * {{{
  * import scalacv.*
  * OpenCv.load()
  *
  * // Process every frame of a file into an edge video. Reading `.mp4` is fine — the container restriction
  * // is the writer's: the default codec is MJPG, which opens only in an `.avi` (see `Codec.Mjpg`).
  * Camera.usingFile("clip.mp4") { cam =>
  *   cam.recordTo("edges.avi")(_.gray.canny(80, 160).convert(ColorConversion.GrayToBgr))
  * }
  *
  * // Grab a single webcam snapshot:
  * Camera.using(0)(_.snapshot().flatMap(_.write("shot.png")))
  * }}}
  *
  * The capture is **caller-owned**: [[close]] it, or acquire it through [[Camera.using]] /
  * [[Camera.usingFile]], which close for you. `Camera` is `AutoCloseable`.
  */
final class Camera private[scalacv] (private val handle: Managed[VideoCapture], sourceLabel: String)
    extends AutoCloseable:

  // Instance members rather than companion ones: a companion `private val` read from this class compiles to
  // a public bytecode field that the API golden would list.

  /** Reads tried per frame before it counts as end-of-stream: enough to ride out a flaky live camera. */
  private final val DefaultAttemptsPerFrame = 3

  /** The recording frame rate when neither the caller nor the source names one. */
  private final val FallbackFps = 30.0

  /** What the backend claims about this source — advisory, every field a `CAP_PROP_*` query. See
    * [[CaptureInfo]]; a live camera commonly reports `frameCount == 0` and an `fps` of `0` until it warms up.
    */
  def info: CaptureInfo = Video.info(handle.get)

  /** The source's reported frame size — advisory (see [[info]]). */
  def size: Size = info.size

  /** The source's reported frames-per-second — advisory, and `0` for a camera that has not delivered yet. */
  def fps: Double = info.fps

  /** The raw `VideoCapture`, **borrowed** — the low-level escape hatch for `Video.frames`, seeking with
    * `CAP_PROP_POS_FRAMES`, or any `org.opencv.videoio.*` call. It stays owned by this `Camera`.
    */
  def capture: VideoCapture = handle.get

  /** Grabs a single frame as an owned [[Image]].
    *
    * `Left(CvError.EndOfStream)` when the stream has ended or the device delivered nothing within
    * `attemptsPerFrame` reads — a camera can drop a frame without being dead, so the default retries a few
    * times. The error names this camera's own source (the file path or the device index), not the bare word
    * "camera". Native decoder failures are also returned as `Left`; programmer errors still throw.
    *
    * On a camera this is the *first frame after warm-up*, not the first frame off the device: [[Camera.open]]
    * discards a few frames so the auto-exposure loop has converged, which is what stops a snapshot taken
    * immediately after opening from being black. Tune or disable that with `CaptureOptions.warmupFrames`.
    *
    * @throws IllegalArgumentException
    *   if `attemptsPerFrame` is less than 1.
    */
  def snapshot(attemptsPerFrame: Int = DefaultAttemptsPerFrame): Either[CvError, Image] =
    Cv.attempt(s"snapshot($sourceLabel)")(Video.framesCopied(handle.get, attemptsPerFrame)(_.nextOption()))
      .flatMap(
        _.map(Image.wrap)
          .toRight(CvError.EndOfStream(sourceLabel, "the stream ended or the device delivered nothing"))
      )

  /** Runs `f` over every frame, each as an owned [[Image]] that is **closed for you** when `f` returns.
    *
    * This is the processing loop to reach for. The `Image` is a caller-safe copy: transform it, detect on it,
    * write it — anything an `Image` allows. It stops at end-of-stream (a file's last frame, a camera's
    * disconnection), which OpenCV cannot tell apart, so a bounded `attemptsPerFrame` rides out dropped frames
    * without turning a dead camera into an endless loop.
    *
    * @throws IllegalArgumentException
    *   if `attemptsPerFrame` is less than 1.
    */
  def foreach(attemptsPerFrame: Int = DefaultAttemptsPerFrame)(f: Image => Unit): Unit =
    Video.frames(handle.get, attemptsPerFrame): frames =>
      frames.foreach(frame => Image.scoped(Image.wrap(Mats.cloneOwned("frame clone", frame)))(f))

  /** [[foreach]] with the three-attempts default; `foreach(attempts)(f)` to change it. Also enables
    * `for frame <- cam do …`.
    */
  def foreach(f: Image => Unit): Unit = foreach()(f)

  /** The next `count` frames as owned [[Image]]s — **each is yours to close** (or take them into a
    * `Using.Manager`). Frames beyond the end of the stream are simply absent, so the result may be shorter.
    *
    * These are live resources in a bare collection, which the type cannot warn you about: prefer [[taking]],
    * which closes them for you, unless you specifically need to hold the frames past a scope.
    *
    * @throws IllegalArgumentException
    *   if `count` is negative or `attemptsPerFrame` is less than 1.
    */
  def take(count: Int, attemptsPerFrame: Int = DefaultAttemptsPerFrame): Seq[Image] =
    require(count >= 0, s"take count cannot be negative, got $count")
    Video.framesCopied(handle.get, attemptsPerFrame)(_.take(count).map(Image.wrap).toList)

  /** Grabs the next `count` frames, runs `use` over them, and closes every one afterwards — on success, on
    * failure, and on exception. The scoped counterpart to [[take]]: reach for this when you need several
    * frames at once (to compare or composite them) without owning their lifetimes.
    *
    * @throws IllegalArgumentException
    *   if `count` is negative or `attemptsPerFrame` is less than 1.
    */
  def taking[A](count: Int, attemptsPerFrame: Int = DefaultAttemptsPerFrame)(use: Seq[Image] => A): A =
    Using.resource(new Image.Scope): scope =>
      val images = take(count, attemptsPerFrame)
      images.foreach(scope.own)
      use(images)

  /** Reads every frame, applies `transform`, and writes the results to `path` as a video; returns the number
    * of frames written.
    *
    * The recorder is sized from the **first transformed frame**, not from [[info]]. So `transform` may
    * resize, as long as it resizes every frame the same way: a size that changes part-way through is a
    * `Left`, and a source that yields no frames at all returns `Right(0)` and creates no file. The first
    * transformed frame also picks the stream's colour mode: a 1-channel transform (such as `_.gray`) records
    * a greyscale video, anything else a colour one. `transform` must hand back 8-bit frames — colour-convert,
    * filter and annotate all do; an operation that widens the depth (a Sobel asked for `OutputDepth.Float32`,
    * a raw disparity map) has to be brought back to 8 bits first, or [[Recorder.write]] rejects it. A frame
    * that fails to encode is a `Left`, as is a recorder that cannot open (an unavailable codec, an unwritable
    * path).
    *
    * @param fps
    *   frames per second for the output; any value not above 0 (`0`, a negative, `NaN`, `-Infinity`) derives
    *   it from the source, falling back to 30 when the source rate is unusable (common for a camera).
    * @param codec
    *   defaults to `Codec.Mjpg`, the one codec videoio can always write — which means `path` should end in
    *   `.avi`, since MJPG does not open in an `.mp4` or `.mkv` container.
    * @param attemptsPerFrame
    *   how many times a frame read is retried before it counts as end-of-stream — see [[foreach]]. The
    *   default of 3 tolerates a flaky live camera; a finite file source can set `1` to avoid the extra
    *   blocking reads at EOF.
    * @throws IllegalArgumentException
    *   if `transform` returns a frame that is not 8-bit ([[Recorder.write]] rejects it), if
    *   `attemptsPerFrame` is less than 1, or if `fps` is `+Infinity` and at least one frame is written
    *   ([[Recorder.open]] rejects it).
    */
  def recordTo(
      path: String,
      fps: Double = 0,
      codec: Codec = Codec.Mjpg,
      attemptsPerFrame: Int = DefaultAttemptsPerFrame
  )(
      transform: Image => Image
  ): Either[CvError, Long] =
    val _ = handle.get
    // The backend's fps is advisory, like its 0x0 size: a non-finite claim is not trusted, so it cannot reach
    // Recorder.open's finite-fps precondition and escape as an IllegalArgumentException.
    val outFps =
      if fps > 0 then fps
      else
        val sourceFps = this.fps
        if sourceFps.isFinite && sourceFps > 0 then sourceFps else FallbackFps
    val sink = Camera.RecordingSink(path, outFps, codec)
    // One attempt around the whole block, recorder close included: a CvError passes through as the Left, and
    // a raw native failure from `transform` or from closing the recorder becomes a NativeCall rather than
    // escaping the Either.
    Cv.attempt(s"recordTo('$path')"):
      Cleanup.releasingAfter(sink.close()):
        foreach(attemptsPerFrame): frame =>
          val processed = transform(frame)
          Cleanup.releasingAfter(processed.close())(sink.write(processed))
        sink.count

  /** The `String` `recordTo` for a `java.nio.file.Path`, with the default fps, codec and attempts; OpenCV
    * writes video by native path string, so the `Path` must be on the default filesystem.
    *
    * @throws IllegalArgumentException
    *   as the `String` `recordTo`.
    */
  def recordTo(path: Path)(transform: Image => Image): Either[CvError, Long] =
    recordTo(path, 0, Codec.Mjpg, DefaultAttemptsPerFrame)(transform)

  /** The `String` `recordTo` for a `java.nio.file.Path`; OpenCV writes video by native path string, so the
    * `Path` must be on the default filesystem.
    *
    * @throws IllegalArgumentException
    *   as the `String` `recordTo`.
    */
  def recordTo(path: Path, fps: Double, codec: Codec, attemptsPerFrame: Int)(
      transform: Image => Image
  ): Either[CvError, Long] =
    val _ = handle.get
    require(attemptsPerFrame >= 1, s"attemptsPerFrame must be at least 1, got $attemptsPerFrame")
    Preconditions
      .defaultFileSystemPath(path)
      .left
      .map(CvError.EncodeFailed(path.toString, _))
      .flatMap(nativePath => recordTo(nativePath, fps, codec, attemptsPerFrame)(transform))

  /** Releases the capture. Idempotent; called for you by [[Camera.using]] / [[Camera.usingFile]] and `Using`.
    */
  def close(): Unit = handle.release()

object Camera:

  /** The output side of [[Camera.recordTo]]: opens its [[Recorder]] lazily on the first frame, counts the
    * frames written, and closes the recorder if one was opened. Failures are thrown, for `recordTo`'s
    * surrounding `Cv.attempt` to turn into its `Left`.
    */
  private final class RecordingSink(path: String, fps: Double, codec: Codec) extends AutoCloseable:
    private var recorder: Option[Recorder] = None
    private var written = 0L

    /** The number of frames written so far. */
    def count: Long = written

    /** Writes one frame, opening the recorder at this frame's size and colour mode if it is the first. */
    def write(processed: Image): Unit =
      val rec = recorder.getOrElse(open(processed))
      // A source that renegotiates its resolution mid-stream (adaptive RTSP, an MSMF format change) is
      // not the transform's mistake, so it is reported rather than left to Recorder.write's `require`,
      // whose IllegalArgumentException would escape recordTo's Either entirely.
      if processed.size != rec.size then
        throw CvError.EncodeFailed(
          path,
          s"the frame size changed mid-stream: the recorder was opened at ${rec.size}, then a frame " +
            s"arrived at ${processed.size}"
        )
      rec.write(processed).getOrThrow
      written += 1

    // The recorder waits for a real frame rather than taking its geometry from `info`. Every field of `info`
    // is a CAP_PROP_* query, and a camera that has not delivered a frame yet answers 0x0 — which would hit
    // Recorder.open's positive-size precondition and throw an IllegalArgumentException out of a method that
    // promises a Left for a recorder that cannot open. A decoded frame cannot misreport its own size. fps has
    // no equivalent source of truth, so recordTo keeps the advisory-with-fallback treatment.
    private def open(first: Image): Recorder =
      // Validate depth and channel count before Recorder.open so invalid first frames never leave an empty
      // 0-frame file on disk.
      val matType = first.mat.`type`()
      require(
        CvType.depth(matType) == CvType.CV_8U,
        s"a recorder needs 8-bit frames, got ${CvType.typeToString(matType)} — convert first, for " +
          "example with convertScaleAbs, or by normalising to 0..255 and converting to CV_8U"
      )
      val channels = first.channels
      if channels != 1 && channels < 3 then
        throw CvError.EncodeFailed(path, s"a colour recorder cannot take a $channels-channel frame")
      val opened = Recorder.open(path, first.size, fps, codec, color = channels != 1).getOrThrow
      recorder = Some(opened)
      opened

    /** Closes the recorder, if the first frame ever opened one. */
    def close(): Unit = recorder.foreach(_.close())

  /** Opens a camera by device index. `Left` if the device does not exist, is busy, or no backend can drive
    * it.
    */
  def open(index: Int, options: CaptureOptions = CaptureOptions.Default): Either[CvError, Camera] =
    Video.open(index, options).map(new Camera(_, s"camera $index"))

  /** Opens a video file, URL (`rtsp://`, `http://`), or `frame_%04d.png` sequence. */
  def openFile(source: String, options: CaptureOptions = CaptureOptions.Default): Either[CvError, Camera] =
    Video.open(source, options).map(new Camera(_, source))

  /** The `String` `openFile` for a `java.nio.file.Path`, with the default options; OpenCV opens video by
    * native path string, so the `Path` must be on the default filesystem.
    */
  def openFile(path: Path): Either[CvError, Camera] = openFile(path, CaptureOptions.Default)

  /** The `String` `openFile` for a `java.nio.file.Path`; OpenCV opens video by native path string, so the
    * `Path` must be on the default filesystem.
    */
  def openFile(path: Path, options: CaptureOptions): Either[CvError, Camera] =
    Preconditions
      .defaultFileSystemPath(path)
      .left
      .map(CvError.LoadFailed(path.toString, _))
      .flatMap(openFile(_, options))

  /** Opens camera `index`, runs `use`, and closes the camera afterwards — even on an exception.
    *
    * The whole `use` body runs inside [[Cv.attempt]], as in [[Image.reading]]: a [[CvError.NativeCall]]
    * thrown by an operation inside the block comes back as a `Left` rather than escaping past the `Either`.
    * Programmer errors (`IllegalArgumentException`, use-after-close) still throw.
    */
  def using[A](index: Int, options: CaptureOptions = CaptureOptions.Default)(
      use: Camera => A
  ): Either[CvError, A] = Scoped.using(open(index, options), s"Camera.using(camera $index)")(use)

  /** Opens `source`, runs `use`, and closes the camera afterwards. The body runs inside [[Cv.attempt]] for
    * the reason given on [[using]].
    */
  def usingFile[A](source: String, options: CaptureOptions = CaptureOptions.Default)(
      use: Camera => A
  ): Either[CvError, A] = Scoped.using(openFile(source, options), s"Camera.usingFile('$source')")(use)

  /** The `String` `usingFile` for a `java.nio.file.Path`, with the default options; OpenCV opens video by
    * native path string, so the `Path` must be on the default filesystem.
    */
  def usingFile[A](path: Path)(use: Camera => A): Either[CvError, A] =
    usingFile(path, CaptureOptions.Default)(use)

  /** The `String` `usingFile` for a `java.nio.file.Path`; OpenCV opens video by native path string, so the
    * `Path` must be on the default filesystem.
    */
  def usingFile[A](path: Path, options: CaptureOptions)(use: Camera => A): Either[CvError, A] =
    Preconditions
      .defaultFileSystemPath(path)
      .left
      .map(CvError.LoadFailed(path.toString, _))
      .flatMap(nativePath => usingFile(nativePath, options)(use))
