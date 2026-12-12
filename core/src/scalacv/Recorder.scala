package scalacv

import java.nio.file.Path

import org.opencv.core.{CvType, Mat}
import org.opencv.videoio.VideoWriter

/* Video writing: the fixed-geometry frame sink behind `Camera.recordTo` and direct recording. Split from
 * Camera.scala because writing is a separate concern from capture — the only thing the two share is the
 * [[Codec]] they both name.
 */

/** Writes [[Image]]s to a video file — the counterpart to [[Camera]] for output.
  *
  * A recorder is fixed at open time to one frame size, fps and codec; every frame written must match that
  * size and be 8-bit. `VideoWriter` is one of the three OpenCV types with a real public `release()`, and the
  * recorder is **caller-owned** — [[close]] it, or use [[Recorder.using]].
  */
final class Recorder private (
    private val handle: Managed[VideoWriter],
    val size: Size,
    path: String,
    color: Boolean
) extends AutoCloseable:

  // Binary-compatible 2-arg constructor retained for v0.4.x callers.
  private[scalacv] def this(handle: Managed[VideoWriter], size: Size) =
    this(handle, size, "", true)

  /** Appends `image` as the next frame. The image is **borrowed**, not consumed. `Left` if OpenCV rejects the
    * write, or if the channel count does not suit the colour mode (a colour recorder needs 3 or more
    * channels, a greyscale one exactly 1); throws `IllegalArgumentException` if the frame size does not match
    * the recorder's, or if the frame is not 8-bit.
    *
    * @throws IllegalArgumentException
    *   if the frame size does not match [[size]], or if the frame is not 8-bit (`CV_8U` depth).
    */
  def write(image: Image): Either[CvError, Unit] = write(image.mat)

  /** Appends a raw `Mat` as the next frame — the borrowing overload, so the zero-copy frames from
    * `Video.frames` can be recorded without the per-frame clone an [[Image]] would require. The Mat is
    * **borrowed**, not consumed. `Left` if OpenCV rejects the write, or if the channel count does not suit
    * the colour mode, as for the [[Image]] overload; throws `IllegalArgumentException` if the frame size does
    * not match the recorder's, or if the frame is not 8-bit.
    *
    * @throws IllegalArgumentException
    *   if the frame size does not match [[size]], or if the frame is not 8-bit (`CV_8U` depth).
    */
  def write(frame: Mat): Either[CvError, Unit] =
    val vw = handle.get
    require(
      frame.cols == size.width.toInt && frame.rows == size.height.toInt,
      s"frame ${frame.cols}x${frame.rows} does not match the recorder's " +
        s"${size.width.toInt}x${size.height.toInt}"
    )
    // `VideoWriter.write` returns void and the encoder never inspects the depth, so a CV_32F or CV_16S frame
    // is accepted, its raw bytes reinterpreted as 8-bit pixels, and a playable file of noise is produced with
    // every call reporting success. This precondition is the only signal that can exist — it sits beside the
    // size check because a wrong-depth frame is the same class of programmer error, per the policy in [[Cv]].
    require(
      CvType.depth(frame.`type`()) == CvType.CV_8U,
      s"a recorder needs 8-bit frames, got ${CvType.typeToString(frame.`type`())} — convert first, for " +
        "example with convertScaleAbs, or by normalising to 0..255 and converting to CV_8U"
    )
    // Unlike the depth, a wrong channel count is data-dependent — a transform that switches to grey
    // mid-stream — so it is a Left. VideoWriter would otherwise encode the reinterpreted bytes silently.
    if !channelsSuitColourMode(frame.channels) then
      val mode = if color then "colour" else "greyscale"
      Left(CvError.EncodeFailed(path, s"a $mode recorder cannot take a ${frame.channels}-channel frame"))
    else Cv.attempt("VideoWriter.write")(vw.write(frame))

  private def channelsSuitColourMode(channels: Int): Boolean =
    if color then channels >= 3 else channels == 1

  /** The raw `VideoWriter`, **borrowed** — the low-level escape hatch. Owned by this `Recorder`. */
  def writer: VideoWriter = handle.get

  /** Finalises and closes the file. Idempotent; called for you by [[Recorder.using]] and `Using`. */
  def close(): Unit = handle.release()

object Recorder:

  /** The frame rate [[open]] and [[using]] record at when the caller names none. */
  private val DefaultFps: Double = 30.0

  /** Validates the opening parameters shared by the `String` and `Path` `open` / `using` entry points. */
  private def requireOpenParams(size: Size, fps: Double): Unit =
    require(fps.isFinite && fps > 0, s"fps must be positive and finite, got $fps")
    // Checked after truncation, the way VideoWriter reads it: Size(0.5, 0.5) is positive and opens a 0x0
    // writer.
    Preconditions.requirePositiveRasterSize("Recorder.open", size, "frame size")

  /** Opens a recorder writing to `path`.
    *
    * @param size
    *   the exact frame size every written frame must have.
    * @param fps
    *   output frames per second.
    * @param codec
    *   defaults to `Codec.Mjpg`, the one codec videoio can always write, because it is served by the built-in
    *   MJPEG writer instead of an optional FFmpeg or system encoder. MJPG opens only in an `.avi`, so the
    *   default and `path`'s extension go together.
    * @param color
    *   `false` for a single-channel (greyscale) stream.
    * @return
    *   `Left` if the writer cannot open — most often an unavailable codec for this build, or an unwritable
    *   path. OpenCV reports that by leaving `isOpened` false rather than throwing.
    * @throws IllegalArgumentException
    *   if `fps` is not positive and finite, or if `size` truncates to less than one whole pixel per side.
    */
  def open(
      path: String,
      size: Size,
      fps: Double = DefaultFps,
      codec: Codec = Codec.Mjpg,
      color: Boolean = true
  ): Either[CvError, Recorder] =
    requireOpenParams(size, fps)
    val vw = VideoWriter()
    // `vw` has no owner until `new Recorder`. `Cv.attempt` returns Left for an OpenCV failure but rethrows
    // RuntimeException and Error, so a null codec or a throw from `isOpened` never becomes a Left. Those
    // paths release here, and so does a Left. A Right is owned only by Managed.
    Cleanup.releasingUnlessRight(vw.release()):
      Cv.attempt(s"VideoWriter.open('$path')")(vw.open(path, codec.fourcc, fps, size.toCv, color))
        .flatMap: opened =>
          if opened && vw.isOpened then Right(new Recorder(Managed(vw), size, path, color))
          else
            Left(
              CvError.LoadFailed(
                path,
                s"VideoWriter could not open with codec $codec — the codec may be unavailable in this " +
                  "OpenCV build, or the path may not be writable. Try Codec.Mjpg with an .avi extension, " +
                  "which encodes with the built-in codecs."
              )
            )

  /** The `String` `open` for a `java.nio.file.Path`, with the default fps, codec and colour; OpenCV opens
    * video by native path string, so the `Path` must be on the default filesystem.
    */
  def open(path: Path, size: Size): Either[CvError, Recorder] =
    open(path, size, DefaultFps, Codec.Mjpg, true)

  /** The `String` `open` for a `java.nio.file.Path`; OpenCV opens video by native path string, so the `Path`
    * must be on the default filesystem.
    */
  def open(path: Path, size: Size, fps: Double, codec: Codec, color: Boolean): Either[CvError, Recorder] =
    requireOpenParams(size, fps)
    Preconditions
      .defaultFileSystemPath(path)
      .left
      .map(CvError.LoadFailed(path.toString, _))
      .flatMap(open(_, size, fps, codec, color))

  /** Opens a recorder, runs `use`, and closes it afterwards — even on an exception. `codec` defaults to
    * `Codec.Mjpg` for the reason given on [[open]]; `path` should end in `.avi` to match it.
    *
    * The whole `use` body runs inside [[Cv.attempt]], as in [[Image.reading]]: a [[CvError.NativeCall]]
    * thrown by an operation inside the block comes back as a `Left` rather than escaping past the `Either`.
    * Programmer errors (`IllegalArgumentException`, use-after-close) still throw.
    *
    * @throws IllegalArgumentException
    *   if `fps` is not positive and finite, or if `size` truncates to less than one whole pixel per side.
    */
  def using[A](
      path: String,
      size: Size,
      fps: Double = DefaultFps,
      codec: Codec = Codec.Mjpg,
      color: Boolean = true
  )(use: Recorder => A): Either[CvError, A] =
    Scoped.using(open(path, size, fps, codec, color), s"Recorder.using('$path')")(use)

  /** The `String` `using` for a `java.nio.file.Path`, with the default fps, codec and colour; OpenCV opens
    * video by native path string, so the `Path` must be on the default filesystem.
    */
  def using[A](path: Path, size: Size)(use: Recorder => A): Either[CvError, A] =
    using(path, size, DefaultFps, Codec.Mjpg, true)(use)

  /** The `String` `using` for a `java.nio.file.Path`; OpenCV opens video by native path string, so the `Path`
    * must be on the default filesystem.
    */
  def using[A](path: Path, size: Size, fps: Double, codec: Codec, color: Boolean)(
      use: Recorder => A
  ): Either[CvError, A] =
    requireOpenParams(size, fps)
    Preconditions
      .defaultFileSystemPath(path)
      .left
      .map(CvError.LoadFailed(path.toString, _))
      .flatMap(nativePath => using(nativePath, size, fps, codec, color)(use))
