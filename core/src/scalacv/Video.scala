package scalacv

import java.nio.file.Path
import java.util.NoSuchElementException

import scala.concurrent.duration.FiniteDuration
import scala.util.Using

import org.opencv.core.{Mat, MatOfInt}
import org.opencv.videoio.{VideoCapture, Videoio}

/** Which videoio backend to ask for.
  *
  * `Any` is the right answer almost always: OpenCV tries its registered backends in priority order and uses
  * the first that can read the source. Naming one is for when that choice is wrong — forcing
  * `CaptureBackend.FFmpeg` on a file that the image-sequence reader would otherwise claim, or forcing
  * `CaptureBackend.V4L2` on Linux so that a camera's native pixel format is honoured.
  *
  * A backend that is not compiled into the OpenCV build on the classpath simply cannot open anything, so
  * naming one turns a working `open` into a failing one. The bytedeco builds do not all carry the same set —
  * this is a portability decision, not a tuning knob.
  */
enum CaptureBackend(val cvValue: Int):

  /** Let OpenCV choose. `CAP_ANY`. */
  case Any extends CaptureBackend(Videoio.CAP_ANY)
  case FFmpeg extends CaptureBackend(Videoio.CAP_FFMPEG)
  case GStreamer extends CaptureBackend(Videoio.CAP_GSTREAMER)

  /** Video4Linux2. Linux cameras. */
  case V4L2 extends CaptureBackend(Videoio.CAP_V4L2)

  /** macOS cameras and files. */
  case AVFoundation extends CaptureBackend(Videoio.CAP_AVFOUNDATION)

  /** Windows Media Foundation. */
  case MediaFoundation extends CaptureBackend(Videoio.CAP_MSMF)

  /** Windows DirectShow. The older of the two Windows camera stacks. */
  case DirectShow extends CaptureBackend(Videoio.CAP_DSHOW)

  /** Reads a numbered image sequence — `frame_%04d.png` — as if it were a video. */
  case ImageSequence extends CaptureBackend(Videoio.CAP_IMAGES)

  /** OpenCV's own MJPEG reader, which is always built in and depends on nothing external. */
  case BuiltinMjpeg extends CaptureBackend(Videoio.CAP_OPENCV_MJPEG)

/** How a capture should be opened.
  *
  * ==Timeouts are best-effort, and off by default==
  *
  * `VideoCapture.read` has no timeout overload and blocks in native code, so a stream that stops delivering
  * hangs the calling thread with nothing scalacv can do about it from the JVM side. OpenCV's only lever is
  * `CAP_PROP_OPEN_TIMEOUT_MSEC` / `CAP_PROP_READ_TIMEOUT_MSEC`, which is:
  *
  *   - **Backend-dependent.** FFMPEG and GStreamer honour them for network sources. V4L2, AVFoundation and
  *     the built-in MJPEG reader ignore them entirely. Nothing in the API reports which you got.
  *   - **Only settable at open time.** `VideoCapture.set` on a not-yet-opened capture returns `false`
  *     (measured), so the values have to travel through the `open(source, backend, params)` overload.
  *   - **Rejected outright by backends that do not understand them.** Measured on this build: opening a local
  *     `.avi` with the timeout parameters attached yields `isOpened == false`, where the same file opens fine
  *     without them. [[Video]] therefore retries without the parameters rather than reporting a failure that
  *     is really "your backend has no timeout support".
  *
  * They default to `None` because of the third point: paying a failed open, plus OpenCV's stderr noise, on
  * every local file to configure something local files never need is the wrong default. Set them for network
  * sources — RTSP, HTTP — where a hang is the failure mode you actually face.
  *
  * ==Why a camera needs warming up and a file does not==
  *
  * A webcam is not ready the instant `open` returns. Auto-exposure, auto-white-balance and auto-gain are
  * closed loops running on the device, and they need a handful of real frames to converge — which is why a
  * naive `open`-then-`snapshot` so often yields a black or badly-under-exposed image and reports it as a
  * success. There is no property to poll for "converged", so the only fix is to pull some frames and throw
  * them away.
  *
  * `warmupFrames` is how many to discard before the capture is handed back. It defaults to `None`, which
  * means "let the source decide": `Video.open(index, …)` discards 5 and `Video.open(source, …)` discards 0.
  * That split is the point — a file or an RTSP URL has no exposure loop, its first frame is exactly as
  * correct as its hundredth, and discarding frames there would silently skip real content. Set it explicitly
  * to override either default (`Some(0)` disables warm-up on a camera).
  *
  * @param backend
  *   which videoio backend to ask for; see [[CaptureBackend]].
  * @param openTimeout
  *   best-effort cap on how long opening the source may block.
  * @param readTimeout
  *   best-effort cap on how long a single frame read may block.
  * @param warmupFrames
  *   how many frames to grab and discard immediately after opening; `None` takes the per-source default
  *   described above.
  */
final case class CaptureOptions(
    backend: CaptureBackend = CaptureBackend.Any,
    openTimeout: Option[FiniteDuration] = None,
    readTimeout: Option[FiniteDuration] = None,
    warmupFrames: Option[Int] = None
):
  locally:
    // Local, not a member: the bound is construction-time validation, not API.
    def requireTimeout(name: String, timeout: Option[FiniteDuration]): Unit =
      require(
        timeout.forall(d => d.toMillis > 0 && d.toMillis <= Int.MaxValue),
        s"$name must be between 1ms and ${Int.MaxValue}ms, got $timeout"
      )
    requireTimeout("openTimeout", openTimeout)
    requireTimeout("readTimeout", readTimeout)
  require(
    warmupFrames.forall(_ >= 0),
    s"warmupFrames cannot be negative, got $warmupFrames"
  )

object CaptureOptions:

  /** `CAP_ANY`, no timeouts. What [[Video.open]] uses when you do not say otherwise. */
  val Default: CaptureOptions = CaptureOptions()

  /** The same timeout for opening and for each read. For network sources; see the class scaladoc for why this
    * is best-effort rather than a guarantee.
    */
  def withTimeout(timeout: FiniteDuration, backend: CaptureBackend = CaptureBackend.Any): CaptureOptions =
    CaptureOptions(backend, Some(timeout), Some(timeout))

/** What the backend claims about an open capture.
  *
  * Every field is a `CAP_PROP_*` query, and every one of them is advisory. A live camera usually reports
  * `frameCount == 0` because the question is meaningless (backends that report `-1` are normalised to `0` by
  * `Video.info`); some containers report a `frameCount` that is off by a frame or two from what actually
  * decodes; `fps` can be `0` for a camera that has not delivered a frame yet. Use these to size a
  * `org.opencv.videoio.VideoWriter` or to show progress — never as a loop bound. The frame count that is true
  * is the one `frames` hands you.
  */
final case class CaptureInfo(
    width: Int,
    height: Int,
    fps: Double,
    frameCount: Long,
    backendName: String
):

  /** `Size(width, height)` as the capture reported it — `0x0` when the backend does not know yet. */
  def size: Size = Size(width.toDouble, height.toDouble)

/** Video capture: opening a source, and walking its frames without leaking one per iteration.
  *
  * ==Why there is no frame `LazyList`==
  *
  * The obvious shape for "the frames of a video" is a lazy sequence, and it is wrong here. `LazyList`
  * **memoises**: once evaluated, a cell holds its head forever so that a second traversal is cheap. Applied
  * to frames, that means every `Mat` the list has ever produced stays reachable — so either nothing is ever
  * released (an unbounded native leak; a 1080p BGR frame is ~6 MB, so a minute at 30 fps is over 10 GB) or
  * frames are released as they are consumed and the list is a field of dangling handles that the *next*
  * traversal hands back as empty Mats. There is no version of the API where memoisation and per-frame release
  * are both correct. Same argument, verbatim, for `Stream`, and for any `Iterator` combinator that retains
  * what it has seen.
  *
  * So the frame source here is an `Iterator` that owns **exactly one** `Mat` and decodes into it in place. It
  * is created inside a scope, it is released when that scope ends, and it holds one frame's worth of native
  * memory no matter how long the video is.
  *
  * ==The borrowing contract, enforced==
  *
  * This is the one place in scalacv where a frame you are handed is **not** yours, and it is the exact
  * opposite of the ownership contract in [[Mats]]. Each element is a [[BorrowedMat]] — a liveness-checked
  * view over the iterator's single decode buffer, **spent the moment the iterator advances or the `frames`
  * block returns**. Every access, including the [[BorrowedMat.mat]] escape hatch, throws
  * `IllegalStateException` once the view is spent, so sequential retention of the view fails loudly. The raw
  * Mat returned by `.mat` is checked only at extraction and remains unsafe to retain. Access must not overlap
  * a pull or close on another thread/fiber: the liveness check is not a lock. Clone inside the loop before
  * handing pixels to concurrent work.
  *
  *   - Do read the view, record it through `frame.mat`, and run the `Ops` extensions over `frame.mat`: those
  *     allocate their own destination and never alias the receiver, so `frame.mat.cvtColor(...)` inside the
  *     loop is correct and yields a Mat you own.
  *   - Need to keep a frame? `frame.clone()` inside the loop — the clone is caller-owned — or
  *     [[framesCopied]], which does that per frame and hands you a [[Managed]].
  *   - `it.toList` still compiles, but every element in the list is spent by the time you look at it: N spent
  *     views, not N frames.
  *
  * {{{
  * Video.open("clip.mp4").map { capture =>
  *   capture.use { c =>
  *     Video.frames(c) { frames =>
  *       frames.map(f => f.mat.cvtColor(ColorConversion.BgrToGray).use(_.findContours().size)).sum
  *     }
  *   }
  * }
  * }}}
  *
  * ==Exception mode==
  *
  * `VideoCapture.setExceptionMode(true)` turns a silent `false` into a `CvException` carrying OpenCV's own
  * message, and [[open]] uses it: a missing file becomes `CvError.NativeCall` quoting the path instead of a
  * bare "it did not open". `frames` deliberately turns it **off** for the duration of the loop, because
  * OpenCV reports end-of-file through the identical exception it uses for a broken stream —
  * `cap.cpp:533 error: (-2:Unspecified error) in function 'grab'`, measured on a clean five-frame file. With
  * exception mode on there is no way to tell "the video ended" from "the camera was unplugged", so the loop
  * would have to treat every real failure as a normal end. Off, `read` returning `false` ends the stream and
  * a genuine decode error still surfaces as `CvError.NativeCall`.
  */
object Video:

  /** Frames discarded from a camera by default: a device with auto-exposure to converge, whose first frame
    * off a cold start is routinely black.
    */
  private val CameraWarmupFrames = 5

  /** Frames discarded from a file or stream by default: none, as there is no exposure loop to converge. */
  private val StreamWarmupFrames = 0

  /** Default failed-read bound for a frame loop: `1`, since a file's first failed `read()` is end-of-file. */
  private[scalacv] val FileAttemptsPerFrame: Int = 1

  /** Opens a camera by device index, with [[CaptureOptions.Default]]. */
  def open(index: Int): Either[CvError, Managed[VideoCapture]] = open(index, CaptureOptions.Default)

  /** Opens a camera by device index.
    *
    * @return
    *   `Left` if the device does not exist, is in use, or no backend can drive it — `isOpened` is checked, so
    *   a capture that cannot deliver frames is an error here and never a silently empty stream. The returned
    *   [[Managed]] is caller-owned; prefer `.use`.
    *
    * @throws IllegalArgumentException
    *   if `index` is negative.
    */
  def open(index: Int, options: CaptureOptions): Either[CvError, Managed[VideoCapture]] =
    require(index >= 0, s"a camera index cannot be negative, got $index")
    // See CaptureOptions for why a camera warms up by default and a file does not.
    openCapture(s"camera $index", options, options.warmupFrames.getOrElse(CameraWarmupFrames))(
      (c, p) => c.open(index, options.backend.cvValue, p),
      c => c.open(index, options.backend.cvValue)
    )

  /** Opens a file, URL or device path, with [[CaptureOptions.Default]]. */
  def open(source: String): Either[CvError, Managed[VideoCapture]] = open(source, CaptureOptions.Default)

  /** Opens a file at `path`, with [[CaptureOptions.Default]]; OpenCV opens video by native path string, so
    * the `Path` must be on the default filesystem.
    */
  def open(path: Path): Either[CvError, Managed[VideoCapture]] = open(path, CaptureOptions.Default)

  /** Opens a file at `path` with explicit `options`; OpenCV opens video by native path string, so the `Path`
    * must be on the default filesystem.
    */
  def open(path: Path, options: CaptureOptions): Either[CvError, Managed[VideoCapture]] =
    Preconditions
      .defaultFileSystemPath(path)
      .left
      .map(CvError.LoadFailed(path.toString, _))
      .flatMap(open(_, options))

  /** Opens a file, URL or device path.
    *
    * @param source
    *   whatever the backend understands: a filesystem path, an `rtsp://` or `http://` URL, a `frame_%04d.png`
    *   sequence pattern, a GStreamer pipeline. OpenCV resolves it itself and knows nothing about classpath
    *   resources.
    * @return
    *   `Left` if the source cannot be opened — a missing file, an unreadable container, no backend for the
    *   protocol. `isOpened` is checked, so this is never a silently empty stream. The returned [[Managed]] is
    *   caller-owned; prefer `.use`.
    *
    * @throws IllegalArgumentException
    *   if `source` is empty.
    */
  def open(source: String, options: CaptureOptions): Either[CvError, Managed[VideoCapture]] =
    require(source.nonEmpty, "a capture source cannot be empty")
    // No warm-up by default: a file or a network stream has no exposure loop to converge, so a discarded
    // frame here is not a throwaway, it is content the caller silently never sees.
    openCapture(source, options, options.warmupFrames.getOrElse(StreamWarmupFrames))(
      (c, p) => c.open(source, options.backend.cvValue, p),
      c => c.open(source, options.backend.cvValue)
    )

  /** What the backend claims about `capture`. Every field is advisory — see [[CaptureInfo]].
    *
    * @throws IllegalArgumentException
    *   if `capture` is not open.
    */
  def info(capture: VideoCapture): CaptureInfo =
    require(capture.isOpened, "cannot describe a capture that is not open")
    CaptureInfo(
      width = math.max(0, capture.get(Videoio.CAP_PROP_FRAME_WIDTH).toInt),
      height = math.max(0, capture.get(Videoio.CAP_PROP_FRAME_HEIGHT).toInt),
      fps = capture.get(Videoio.CAP_PROP_FPS),
      frameCount = math.max(0L, capture.get(Videoio.CAP_PROP_FRAME_COUNT).toLong),
      backendName = capture.getBackendName
    )

  /** Runs `f` over the capture's frames, borrowing a single decode buffer for the whole traversal.
    *
    * Each element is a [[BorrowedMat]]: a liveness-checked view over that one buffer, valid from the `next()`
    * that produced it until the iterator is next asked for anything — `hasNext` included, since asking
    * decodes over the same memory — and spent for good when this method returns, on the exception path too.
    * Sequential access to an already-spent view throws `IllegalStateException` before JNI. Do not race an
    * access with advancing or closing the source: the check does not lock the buffer. The raw `.mat` result
    * is checked only at extraction. Read the view, record it or run `Ops` operations through `frame.mat`
    * (those allocate their own output and never alias the receiver), and `frame.clone()` the ones you need to
    * keep — or use [[framesCopied]], which does that for you.
    *
    * `capture` is borrowed too: it is neither released nor rewound, so calling `frames` again resumes from
    * wherever the previous traversal stopped. That is what makes partial consumption — `_.take(10)` — behave
    * the way it reads.
    *
    * @param attemptsPerFrame
    *   how many consecutive failed `read()` calls end the stream. `1` — the default — is right for a file,
    *   where the first `false` is end-of-file. A live camera can drop a frame without the stream being over,
    *   and a small value (2–5) rides that out. It is a **bound**, not a retry-forever: `read` blocks in
    *   native code with no timeout of its own (see [[CaptureOptions]]), so an unbounded loop would turn a
    *   dead camera into a hung thread that also spins.
    * @throws CvError.NativeCall
    *   if OpenCV fails while decoding. End-of-stream is not an error and does not throw.
    * @throws IllegalArgumentException
    *   if `attemptsPerFrame` is less than 1, or if `capture` is not open.
    */
  def frames[A](capture: VideoCapture, attemptsPerFrame: Int = FileAttemptsPerFrame)(
      f: Iterator[BorrowedMat] => A
  ): A =
    Using.resource(FrameSource(capture, attemptsPerFrame)): source =>
      val iterator = FrameIterator(source)
      // Retiring the iterator before its source closes is what makes a retained iterator inert rather
      // than dangerous: `read` on a released buffer would quietly reallocate it, handing back a real
      // frame in a Mat that nothing owns any more and nobody will free.
      try f(iterator)
      finally iterator.retire()

  /** As `frames`, but each frame is cloned into a caller-owned [[Managed]].
    *
    * The copy is what makes the frame keepable: it has its own pixel buffer, so it stays valid after the
    * iterator moves on and after this method returns. The price is one allocation and one full-frame copy per
    * frame, which is why it is not the default.
    *
    * The clone happens as you pull, not up front — frames you never reach are never copied. Everything you
    * *do* pull is yours to release after a successful callback; `Using.Manager` or a `.use` per frame is the
    * way to not forget. Acquisition is transactional: if traversal, the callback or source cleanup throws,
    * every still-owned clone (and its managed successors) is released before the error propagates. Successful
    * callbacks still transfer all outstanding owners, even those omitted from the return value.
    *
    * {{{
    * Using.Manager { use =>
    *   val frames = Video.framesCopied(c)(_.take(3).toVector).map(use(_))
    *   frames.foreach(m => process(m.get))
    * }
    * }}}
    *
    * @throws CvError.NativeCall
    *   if OpenCV fails while decoding or cloning a frame. End-of-stream is not an error and does not throw.
    * @throws IllegalArgumentException
    *   if `attemptsPerFrame` is less than 1, or if `capture` is not open.
    */
  def framesCopied[A](capture: VideoCapture, attemptsPerFrame: Int = FileAttemptsPerFrame)(
      f: Iterator[Managed[Mat]] => A
  ): A =
    Using.resource(new NativeScope): pending =>
      val result = frames(capture, attemptsPerFrame): it =>
        f(it.map(frame => pending.own(Mats.cloneOwned("frame clone", frame))))
      pending.detachAll()
      result

  /** Opens a fresh `VideoCapture`, releasing it on every failure path.
    *
    * `withParams` and `plain` are the same call with and without the timeout parameters; see
    * [[CaptureOptions]] for why the parameterised form needs a fallback rather than being the only attempt.
    *
    * `warmup` is the already-resolved frame count — the caller has applied the per-source default, so this
    * takes a plain `Int` and not the `Option`.
    */
  private def openCapture(source: String, options: CaptureOptions, warmup: Int)(
      withParams: (VideoCapture, MatOfInt) => Boolean,
      plain: VideoCapture => Boolean
  ): Either[CvError, Managed[VideoCapture]] =
    val capture = VideoCapture()
    Cleanup.releasingUnlessRight(capture.release()):
      Cv.attempt(s"VideoCapture.open($source)"):
        // On for the open: it is the difference between "could not open '/x/y.mp4'" and a bare false.
        // Turned off before the capture escapes, so that frames() sees the mode it needs anyway.
        capture.setExceptionMode(true)
        val opened = timeoutParams(options) match
          case None => plain(capture)
          case Some(params) =>
            params.use(p => swallowing(withParams(capture, p))) || plain(capture)
        if !opened || !capture.isOpened then
          throw CvError.LoadFailed(
            source,
            "VideoCapture.open reported failure without an OpenCV message — the source may not exist, " +
              "may be in use, or no available backend can read it"
          )
        capture.setExceptionMode(false)
        // Strictly AFTER exception mode goes off, and that ordering is load-bearing. With it still on, a
        // camera that merely drops a frame during warm-up throws a CvException, the enclosing Cv.attempt
        // turns it into a Left and the Left check below releases the capture — so a working device would be
        // reported as "could not open" because of a single dropped frame. Off, a failed grab is a plain
        // `false` and we simply stop discarding.
        //
        // grab() rather than read(): warm-up only needs the device to advance its pipeline, and grab
        // skips the decode and the copy into a Mat that read() would pay for a frame nobody looks at.
        // `forall` stops at the first failed grab, exactly as the warm-up must.
        val _ = (0 until warmup).forall(_ => capture.grab())
        Managed(capture)

  /** The timeout settings as the `MatOfInt` of key/value pairs that `open` takes, or `None` if neither is
    * set. Caller-owned: it is a `Mat`, and it has to outlive the `open` call and no longer.
    */
  private def timeoutParams(options: CaptureOptions): Option[Managed[MatOfInt]] =
    def pair(key: Int, timeout: Option[FiniteDuration]): Seq[Int] =
      timeout.toSeq.flatMap(d => Seq(key, d.toMillis.toInt))
    val pairs =
      pair(Videoio.CAP_PROP_OPEN_TIMEOUT_MSEC, options.openTimeout) ++
        pair(Videoio.CAP_PROP_READ_TIMEOUT_MSEC, options.readTimeout)
    if pairs.isEmpty then None
    else Some(Managed(Mats.fillNative("Video.timeoutParams")(MatOfInt())(_.fromArray(pairs*))))

  /** Runs a speculative open. Exception mode is on at this point, so a backend that rejects the timeout
    * parameters throws rather than returning `false`; both mean the same thing here — try again without them
    * — and the error from the *fallback* attempt is the one worth reporting.
    *
    * Two thrown shapes mean "rejected". A `cv::Exception` arrives as `CvException`, but exception mode's
    * other failures (`std::bad_alloc`, `std::out_of_range`, unknown) arrive as a **bare**
    * `java.lang.Exception` — `throwJavaException`'s fallback. Both are classified by [[Cv.isNativeFailure]],
    * the same rule `Cv.attempt` uses, so genuine programmer errors still propagate.
    */
  private def swallowing(open: => Boolean): Boolean =
    try open
    catch case e: Exception if Cv.isNativeFailure(e) => false

  /** One borrow scope over a capture: the exception-mode save/restore plus the single-buffer read loop with
    * `attemptsPerFrame`. This is **the** read step of the whole library — [[frames]] builds its iterator on
    * it and scalacv.zio's `frameStream` pulls it directly — extracted because the two read loops had already
    * diverged once (the zio side lacked the `attemptsPerFrame` retry), and a second divergence in the code
    * that decides "end of stream vs broken stream" is how a file's EOF becomes a failed stream in one backend
    * and not the other.
    *
    * Lifecycle: [[FrameSource.apply]] saves the caller's exception mode and forces it off; [[close]] spends
    * the outstanding view, releases the buffer, and puts the caller's mode back. The capture itself is
    * borrowed throughout and is never released or rewound.
    *
    * Not thread-safe by design: a frame source is a single-consumer pull stream, exactly like the `Iterator`
    * [[frames]] wraps it in. The liveness flag it flips on the views is the one piece that is visibility-safe
    * across threads (see [[BorrowedMat]]), because a zio consumer can outlive the pull by a fiber hop.
    */
  private[scalacv] final class FrameSource private (
      capture: VideoCapture,
      attemptsPerFrame: Int,
      callerExceptionMode: Boolean,
      buffer: Mat
  ) extends AutoCloseable:

    /** The view handed out by the most recent successful read. Invalidated by the next read attempt —
      * successful or not, since even a failed `read` may have clobbered the buffer — and by [[close]].
      */
    private var current: Option[BorrowedMat] = None
    private var closed = false

    /** Spends the outstanding view, if any. Also called by `FrameIterator.retire`, so a view smuggled out of
      * a `frames` block dies with the block and not only with the (immediately following) close.
      */
    private[scalacv] def invalidateCurrent(): Unit =
      current.foreach(_.invalidate())
      current = None

    /** Decodes the next frame into the shared buffer and hands out a live view of it, or `None` at
      * end-of-stream.
      *
      * `attemptsPerFrame` is a bound on *consecutive* failed reads, not a retry-forever: `read` blocks in
      * native code with no timeout of its own, so an unbounded loop would turn a dead camera into a hung
      * thread that also spins. The first failed read after a success simply starts the count over.
      *
      * @throws IllegalStateException
      *   if this source has been closed; rejected before the released buffer can reach the decoder.
      * @throws CvError.NativeCall
      *   if OpenCV fails mid-decode. End-of-stream is `None`, never an error — with exception mode forced off
      *   (see [[FrameSource.apply]]) a clean EOF is a `false` here, not a `CvException`.
      */
    def nextFrame(): Option[BorrowedMat] =
      if closed then throw IllegalStateException("this frame source has already been closed")
      invalidateCurrent()
      // Some backends signal a dropped frame by returning true with nothing decoded, which would otherwise
      // surface as an empty Mat that looks like a legitimate frame.
      val decoded =
        (1 to attemptsPerFrame).exists(_ =>
          Cv.orThrow("VideoCapture.read")(capture.read(buffer)) && !buffer.empty()
        )
      if decoded then
        val view = new BorrowedMat(buffer)
        current = Some(view)
        current
      else None

    /** Ends the borrow: spends the outstanding view, releases the buffer, and hands the capture back with the
      * exception mode it had on entry. Idempotent, because both `Using`-style scopes and zio finalizers
      * promise "exactly once" only as hard as the release is cheap to repeat.
      */
    def close(): Unit =
      if !closed then
        closed = true
        invalidateCurrent()
        Cleanup.releasingAfter(capture.setExceptionMode(callerExceptionMode))(buffer.release())

  private[scalacv] object FrameSource:

    /** Starts a borrow over `capture`: saves the caller's exception mode, then forces it off for the
      * duration. See the [[Video]] scaladoc for why — with exception mode on, plain end-of-file throws the
      * identical `CvException` a broken stream does, and the loop could not tell a finished video from a dead
      * camera.
      *
      * The `isOpened` require is the synchronous twin of the typed `CvError.LoadFailed` check zio's
      * `frameStream` performs in its error channel. Both exist, deliberately: a not-open capture reads as an
      * instantly-empty stream, and "a video with no frames in it" is the one failure shape neither layer may
      * produce. Here — a synchronous API, where handing a dead capture to a frame loop is a programmer error
      * — the check is an `IllegalArgumentException`; in zio it is a typed failure, because a stream
      * constructor that throws is a defect, not a failure.
      */
    def apply(capture: VideoCapture, attemptsPerFrame: Int): FrameSource =
      require(attemptsPerFrame >= 1, s"attemptsPerFrame must be at least 1, got $attemptsPerFrame")
      require(
        capture.isOpened,
        "cannot read frames from a capture that is not open — that would be an empty stream that looks " +
          "like a video with no frames in it. Open it with Video.open, which reports failure as a Left."
      )
      val callerExceptionMode = capture.getExceptionMode
      val buffer = Mat()
      Cleanup.releasingOnFailure(buffer.release()):
        capture.setExceptionMode(false)
        new FrameSource(capture, attemptsPerFrame, callerExceptionMode, buffer)

  /** The one-buffer frame iterator. See the [[Video]] scaladoc for why it is not a `LazyList`.
    *
    * `pending` is what makes `hasNext` idempotent: without it, `hasNext; hasNext; next()` would decode two
    * frames and discard the first — a silent frame-dropper, and `for (f <- frames)` desugars to exactly that
    * shape. Decoding ahead by one frame is also what spends the *previous* view at the first `hasNext` after
    * it was handed out: [[FrameSource.nextFrame]] invalidates the outstanding view before it overwrites the
    * buffer, so a retained reference fails as `IllegalStateException` instead of silently showing the next
    * frame's pixels.
    */
  private final class FrameIterator(source: FrameSource) extends Iterator[BorrowedMat]:

    private var pending: Option[BorrowedMat] = None
    private var finished = false
    private var retired = false

    def hasNext: Boolean = decodeAhead().isDefined

    def next(): BorrowedMat =
      decodeAhead() match
        case Some(view) =>
          pending = None
          view
        case None =>
          throw NoSuchElementException(
            if finished && !retired then
              "the capture has no more frames; the stream ended or the backend stopped delivering"
            else
              "this frame iterator belongs to a Video.frames block that has already returned; its buffer " +
                "was released with the block. Use Video.framesCopied if you need frames that outlive the " +
                "scope."
          )

    /** The frame waiting to be handed out, decoding the next one only when none is waiting. */
    private def decodeAhead(): Option[BorrowedMat] =
      if pending.isEmpty && !finished then
        pending = source.nextFrame()
        finished = pending.isEmpty
      pending

    /** Ends the traversal for good. Called when the owning `frames` scope exits, so that an iterator someone
      * kept hold of reports "no more frames" instead of decoding into a released buffer — and so the view it
      * last handed out is spent with the block, not one `close()` later.
      */
    def retire(): Unit =
      retired = true
      pending = None
      finished = true
      source.invalidateCurrent()
