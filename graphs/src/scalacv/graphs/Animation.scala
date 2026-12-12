package scalacv.graphs

import java.nio.file.{Files, Path}
import java.util.ArrayList

import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import org.opencv.core.{Mat, MatOfInt}
import org.opencv.imgcodecs.{Animation as CvAnimation, Imgcodecs}

import scalacv.*

/** Animation — a drawing that is a function of the frame number, rendered to a video.
  *
  * The natural extension of a composable [[Picture]]: describe frame `i` as `frame(i)`, and [[record]] draws
  * every frame onto a fresh canvas and writes them out through a [[Recorder]]. Creative coding, a rendered
  * data animation, a synthetic test clip — all fall out of the same graphics vocabulary.
  *
  * {{{
  * // `.avi`, not `.mp4`: the default codec is MJPG, which opens only in an AVI container — see [[Codec.Mjpg]].
  * Animation.record("spin.avi", frames = 60, width = 320, height = 240) { i =>
  *   Picture.regularPolygon(Point(160, 120), sides = 5, radius = 80, rotation = i * 6)
  *     .strokeColor(Color.hsl(i * 6, 0.8, 0.6)).strokeWidth(3)
  * }
  * }}}
  */
object Animation:

  private given Releasable[CvAnimation] = Releasable.nativeHandle

  /** Removes a half-written output after a failed render or encode. A truncated video or GIF still opens in a
    * player, so a partial file reads as success; deleting it makes a failure a failure. Best-effort — a
    * cleanup that itself fails must not mask the original error, so it is suppressed on `cause` instead.
    */
  private def deletePartial(path: String, cause: Throwable): Unit =
    try Files.deleteIfExists(Path.of(path)): Unit
    catch case NonFatal(e) => cause.addSuppressed(e)

  /** OpenCV's GIF loop count that repeats the animation forever. */
  private val GifLoopForever = 0

  /** GIF loop count that plays the animation once. */
  private val GifPlayOnce = 1

  /** Converts a frame rate in frames per second to a per-frame duration in milliseconds. */
  private val MillisPerSecond = 1000.0

  private val DefaultVideoFps = 30.0
  private val DefaultGifFps = 15.0

  private def deletingPartialOnFailure[A](path: String)(body: => Either[CvError, A]): Either[CvError, A] =
    try
      val result = body
      result.left.foreach(deletePartial(path, _))
      result
    catch
      case failure: Throwable =>
        deletePartial(path, failure)
        throw failure

  /** Rejects a negative frame count, naming the parameter `name`. */
  private def requireFrameCount(name: String, n: Int): Unit =
    require(n >= 0, s"$name cannot be negative, got $n")

  private def requireGifParams(frames: Int, fps: Double): Unit =
    requireFrameCount("frames", frames)
    require(fps.isFinite && fps > 0, s"fps must be positive, got $fps")

  private def defaultEncodePath(path: Path): Either[CvError, String] =
    Preconditions.defaultFileSystemPath(path).left.map(CvError.EncodeFailed(path.toString, _))

  /** Frame `i` as the picture `frame(i)` drawn on a fresh `width`×`height` `background` canvas, owned by the
    * caller.
    */
  private def renderer(width: Int, height: Int, background: Color)(frame: Int => Picture): Int => Image =
    i => frame(i).render(width, height, background)

  /** Renders `count` frames as owned canvases, in frame order. If rendering throws, the canvases already
    * built are closed before the exception propagates: nobody else holds them yet.
    */
  private def renderAll(count: Int)(render: Int => Image): List[Image] =
    // Accumulated in a buffer rather than by `List.tabulate`: tabulate has nowhere to put the canvases it
    // already built when element k throws, so they would leak.
    val rendered = ArrayBuffer.empty[Image]
    Cleanup.releasingOnFailure(closeAll(rendered)):
      (0 until count).foreach(i => rendered += render(i))
      rendered.toList

  /** Closes every image, even after one close throws; the first failure propagates with the later ones ranked
    * and suppressed on it by [[Cleanup.preferFailure]].
    */
  private def closeAll(images: Iterable[Image]): Unit =
    Cleanup.releaseAll(images)(_.close())

  /** Renders `frames` frames — each the picture `frame(i)` drawn on a `width`×`height` `background` canvas —
    * and writes them to `path` as a video at `fps`. Returns the number of frames written, or a `Left` if the
    * recorder cannot open or a frame fails to encode. Zero frames creates no file and answers `Right(0)`, as
    * [[gif]] and [[Camera.recordTo]] do; no other argument is checked then.
    *
    * @param codec
    *   defaults to [[Codec.Mjpg]], the one codec videoio can always write, because it is served by the
    *   built-in MJPEG writer rather than by an FFmpeg plugin the natives may not ship. That makes `path`'s
    *   extension part of the contract: MJPG opens only in an `.avi`, so a `.mp4` fails to open even though
    *   the codec itself is present. Pass [[Codec.Mp4v]] with an `.mp4` only on a build you know has FFmpeg.
    * @throws IllegalArgumentException
    *   if `frames` is negative; and, only when `frames` is positive, if `fps` is not positive and finite, if
    *   the canvas is not positive on both sides, or if a `frame(i)` picture is invalid (a non-finite
    *   transform or text scale). The partial file is deleted first. Render, encode and close failures that
    *   are a [[CvError]] come back as a `Left` here, and the partial file is deleted for them too, unlike
    *   [[gif]], which throws a render-time `CvError`. A raw native render, encode or close failure comes back
    *   as `Left(CvError.NativeCall)`.
    */
  def record(
      path: String,
      frames: Int,
      width: Int,
      height: Int,
      fps: Double = DefaultVideoFps,
      background: Color = Color.Black,
      codec: Codec = Codec.Mjpg
  )(frame: Int => Picture): Either[CvError, Long] =
    requireFrameCount("frames", frames)
    if frames == 0 then Right(0L)
    else
      Recorder
        .open(path, Size(width.toDouble, height.toDouble), fps, codec)
        .flatMap: recorder =>
          // The recorder is closed exactly once however the loop ends, and the close runs BEFORE
          // `deletePartial` — the writer holds the file, and an open file will not delete on Windows. A close
          // failure is ranked against the loop's failure by the shared Cleanup policy, so a fatal close error
          // wins over a recorded CvError instead of being lost. Cv.attempt turns a CvError or raw native
          // failure (a failed render, encode or close) into a Left; a bad Picture's IllegalArgumentException
          // stays a throw. The partial file is deleted on both paths.
          deletingPartialOnFailure(path):
            Cv.attempt(s"Animation.record('$path')"):
              Cleanup.releasingAfter(recorder.close())(
                writeAll(recorder, frames)(renderer(width, height, background)(frame))
              )
              frames.toLong

  /** The `String` [[record]] for a `java.nio.file.Path`, with the default fps, background and codec. OpenCV
    * writes video by native path string, so the `Path` must be on the default filesystem.
    */
  def record(path: Path, frames: Int, width: Int, height: Int)(frame: Int => Picture): Either[CvError, Long] =
    record(path, frames, width, height, DefaultVideoFps, Color.Black, Codec.Mjpg)(frame)

  /** The `String` [[record]] for a `java.nio.file.Path`. OpenCV writes video by native path string, so the
    * `Path` must be on the default filesystem.
    */
  def record(
      path: Path,
      frames: Int,
      width: Int,
      height: Int,
      fps: Double,
      background: Color,
      codec: Codec
  )(frame: Int => Picture): Either[CvError, Long] =
    requireFrameCount("frames", frames)
    defaultEncodePath(path).flatMap(record(_, frames, width, height, fps, background, codec)(frame))

  /** Renders and writes frames `0 until frames` in order, closing each canvas after its write. A failed
    * encode is thrown as its [[CvError]]; the caller owns and closes `recorder`.
    */
  private def writeAll(recorder: Recorder, frames: Int)(render: Int => Image): Unit =
    (0 until frames).foreach: i =>
      val canvas = render(i)
      Cleanup.releasingAfter(canvas.close()):
        recorder.write(canvas).getOrThrow

  /** Renders `count` frames as owned [[Image]]s (each `frame(i)` on a fresh `width`×`height` `background`
    * canvas) — for feeding elsewhere than a file. **Each image is yours to close.**
    *
    * These are live resources in a bare collection, which the type cannot warn you about: prefer [[foreach]],
    * which closes each canvas for you, unless you specifically need to hold the frames past a scope. All
    * `count` canvases are alive at once here, so the peak native cost is `count × width × height × 3` bytes —
    * about 6 MB per frame at 1080p.
    *
    * Strict, and deliberately not a `LazyList`: a lazy sequence memoises, so every canvas it has ever yielded
    * stays reachable behind ~16 bytes of JVM heap — no GC pressure at all against a multi-megabyte native
    * buffer — and a second traversal after the caller has closed them, which is the whole reason to reach for
    * a re-traversable lazy type, hands back spent handles that throw. [[Video]] spells the argument out.
    *
    * If `frame` throws partway through, the canvases already rendered are closed before the exception
    * propagates: the `Seq` that would have carried them never reaches the caller, so nobody else can.
    *
    * A `count` of zero renders nothing and returns an empty `Seq`; no other argument is checked then.
    *
    * @throws IllegalArgumentException
    *   if `count` is negative; and, only when `count` is positive, if the canvas is not positive on both
    *   sides, or if a `frame(i)` picture is invalid (a non-finite transform or text scale).
    */
  def frames(count: Int, width: Int, height: Int, background: Color = Color.Black)(
      frame: Int => Picture
  ): Seq[Image] =
    requireFrameCount("count", count)
    renderAll(count)(renderer(width, height, background)(frame))

  /** Renders `count` frames one at a time and hands each to `f` as an owned [[Image]] that is **closed for
    * you** when `f` returns — on success, on failure, and on exception.
    *
    * This is the streaming form to reach for, and the one to use for anything long: exactly one canvas is
    * live at a time, so the peak native cost is a single frame however large `count` is. [[frames]] is the
    * counterpart for when the frames must outlive a scope, at `count` canvases held at once.
    *
    * {{{
    * Animation.foreach(900, 1920, 1080)(myPicture) { canvas =>
    *   recorder.write(canvas).getOrThrow
    * }
    * }}}
    *
    * A `count` of zero never calls `f`; no other argument is checked then.
    *
    * @throws IllegalArgumentException
    *   if `count` is negative; and, only when `count` is positive, if the canvas is not positive on both
    *   sides, or if a `frame(i)` picture is invalid (a non-finite transform or text scale).
    */
  def foreach(count: Int, width: Int, height: Int, background: Color = Color.Black)(
      frame: Int => Picture
  )(f: Image => Unit): Unit =
    requireFrameCount("count", count)
    val render = renderer(width, height, background)(frame)
    (0 until count).foreach(i => Image.scoped(render(i))(f))

  /** Renders `frames` frames and writes them to `path` as an **animated GIF** at `fps` — the shareable format
    * for a short loop (a demo, a rendered chart animation). `loop` true repeats forever. Returns the number
    * of frames written, or a `Left` if encoding or its native staging fails. Zero frames creates no file and
    * answers `Right(0)`; only `frames` and `fps` are checked then.
    *
    * GIF is 256 colours per frame; OpenCV dithers to fit. For full-colour or long clips, use [[record]] to a
    * video instead.
    *
    * ==Peak memory: every frame is held natively at once==
    *
    * `imwriteanimation` takes the whole animation in a single call, so unlike [[record]] — which streams one
    * canvas at a time through the writer — this renders and holds **all `frames` canvases in native memory
    * until the encode returns**: a peak of `frames × width × height × 3` bytes, about 6 MB per frame at 1080p
    * (a 60-frame 1080p GIF peaks near 373 MB). That is the exact accumulation [[Video.frames]] warns against,
    * forced here by the encoder's API; keep GIFs short and small, and reach for [[record]] past that.
    *
    * @throws IllegalArgumentException
    *   if `frames` is negative or `fps` is not positive; and, only when `frames` is positive, if the canvas
    *   is not positive on both sides, or if a `frame(i)` picture is invalid (a non-finite transform or text
    *   scale).
    * @throws CvError
    *   if rendering a frame fails natively. Only the encode answers a `Left`; every frame is rendered before
    *   the encode starts, so a render-time `CvError` escapes as a throw here where [[record]] returns it as a
    *   `Left`.
    */
  def gif(
      path: String,
      frames: Int,
      width: Int,
      height: Int,
      fps: Double = DefaultGifFps,
      background: Color = Color.Black,
      loop: Boolean = true
  )(frame: Int => Picture): Either[CvError, Long] =
    requireGifParams(frames, fps)
    if frames == 0 then Right(0L)
    else
      val images = renderAll(frames)(renderer(width, height, background)(frame))
      Cleanup.releasingAfter(closeAll(images)):
        deletingPartialOnFailure(path)(encodeGif(path, images, fps, loop))

  /** The `String` [[gif]] for a `java.nio.file.Path`, with the default fps, background and loop. OpenCV
    * writes images by native path string, so the `Path` must be on the default filesystem.
    */
  def gif(path: Path, frames: Int, width: Int, height: Int)(frame: Int => Picture): Either[CvError, Long] =
    gif(path, frames, width, height, DefaultGifFps, Color.Black, true)(frame)

  /** The `String` [[gif]] for a `java.nio.file.Path`. OpenCV writes images by native path string, so the
    * `Path` must be on the default filesystem.
    */
  def gif(
      path: Path,
      frames: Int,
      width: Int,
      height: Int,
      fps: Double,
      background: Color,
      loop: Boolean
  )(frame: Int => Picture): Either[CvError, Long] =
    requireGifParams(frames, fps)
    defaultEncodePath(path).flatMap(gif(_, frames, width, height, fps, background, loop)(frame))

  /** Hands every canvas to `imwriteanimation` in one call. The caller owns and closes `images`. */
  private def encodeGif(
      path: String,
      images: List[Image],
      fps: Double,
      loop: Boolean
  ): Either[CvError, Long] =
    Cv.attempt(s"imwriteanimation('$path')") {
      Managed(CvAnimation()).use: anim =>
        anim.set_loop_count(if loop then GifLoopForever else GifPlayOnce)
        anim.set_frames(ArrayList[Mat](images.map(_.mat).asJava))
        val durationMs = math.max(1L, math.min(Int.MaxValue.toLong, math.round(MillisPerSecond / fps))).toInt
        Managed.use(MatOfInt()): durations =>
          durations.fromArray(Array.fill(images.size)(durationMs)*)
          anim.set_durations(durations)
          Imgcodecs.imwriteanimation(path, anim)
    }.flatMap {
      case true => Right(images.size.toLong)
      case false => Left(CvError.EncodeFailed(path, "imwriteanimation returned false"))
    }
