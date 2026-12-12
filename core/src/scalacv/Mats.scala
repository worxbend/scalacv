package scalacv

import org.opencv.core.{CvType, Mat, Scalar as CvScalar}
import org.opencv.imgproc.Imgproc

/** Helpers that do not belong on a Mat: the single place a destination Mat is allocated, the shared greyscale
  * reduction, and small lifts between native memory and plain Scala data.
  *
  * ==The ownership contract==
  *
  * Every `Mat` operation in `scalacv` (the imgproc verbs, the effects, the deskew pipeline) is **pure with
  * respect to its receiver**: it allocates a fresh destination Mat, writes the result there, and hands that
  * back as a `Managed[Mat]` that the **caller now owns and must release**. The receiver is never written to,
  * never released, and never aliased into the result — the two Mats have different `dataAddr()`s, so
  * releasing one cannot invalidate the other. Nothing takes ownership of the receiver either, which is why an
  * op can be applied to a borrowed Mat (a video frame, a detector's input) without any transfer-of-ownership
  * ceremony at the call site. There are no in-place variants; if one is ever added it will say so in its name
  * and return `Unit`, so that a mutating call can never be mistaken for a pure one at a glance.
  *
  * The corollary is that a two-step pipeline written naively strands a Mat:
  *
  * {{{
  * val edges = src.gaussianBlur(Size(5, 5), 1.5).get.canny(50, 150) // the blur's Managed is never released
  * }}}
  *
  * The `pipe` extension on `Managed[Mat]` exists for exactly that shape: it feeds the intermediate to the
  * next stage and releases it once that stage has produced its own output, so the intermediate cannot be
  * leaked and cannot be used after the chain moves on. [[chain]] is the n-stage form. `Managed.use` would
  * also free the intermediate, but `pipe` does two things more: if releasing the input throws, it releases
  * the stage's output before rethrowing instead of stranding it, and the output joins whatever ownership
  * scope held the input (a scoped image, a borrowed frame), so the chain stays owned by it.
  *
  * ==Errors==
  *
  * Preconditions that are programmer errors (an even Gaussian kernel, a zero target size) are `require`d and
  * throw `IllegalArgumentException`. Everything OpenCV itself rejects arrives as a `CvException` from native
  * code and is rethrown as [[CvError.NativeCall]] naming the operation — see [[Cv]]. In that case the
  * half-built destination Mat is released before the throw propagates, so a failed op leaks nothing.
  *
  * ==The exception: drawing==
  *
  * The `draw*` and `fill*` extensions **mutate the receiver**. OpenCV's drawing functions have no
  * out-of-place form — they rasterise straight into the image you give them — so pretending otherwise would
  * mean cloning a full frame per annotation, which is precisely what a per-frame overlay cannot afford.
  * Instead the mutation is made obvious in the names: every drawing call is `drawSomething` or
  * `fillSomething` and returns `Unit`, so no call site can mistake one for a pure transform.
  */
object Mats:

  /** Runs `stages` in order, releasing each intermediate as soon as the next stage has consumed it.
    *
    * `src` is borrowed and never released — it belongs to whoever created it. Everything the stages allocate
    * except the final result is released, including when a stage throws. Equivalent to a fold of [[pipe]],
    * which is exactly how it is implemented; it exists because a long pipeline reads better as a list of
    * stages than as a chain of nested lambdas.
    *
    * {{{
    * Mats.chain(frame)(
    *   _.cvtColor(ColorConversion.BgrToGray),
    *   _.gaussianBlur(Size(5, 5), 1.5),
    *   _.canny(50, 150)
    * )
    * }}}
    *
    * @throws IllegalArgumentException
    *   if `stages` is empty.
    */
  def chain(src: Mat)(stages: (Mat => Managed[Mat])*): Managed[Mat] =
    require(
      stages.nonEmpty,
      "chain needs at least one stage: with none there is no owned Mat to return, and returning the " +
        "source would hand back something the caller does not own"
    )
    stages.tail.foldLeft(stages.head(src))(_.pipe(_))

  /** Allocates the destination, runs the native call, and wraps the result.
    *
    * Package-private, and the single place a destination Mat is created, so the ownership contract is
    * enforced in one spot rather than at every operation in Ops.scala. If the native call throws, the
    * destination is released before the exception propagates — otherwise every failed operation would leak a
    * Mat that no caller ever saw and therefore could not free. A throwing release follows `Using`'s
    * precedence ([[Cleanup]]), the same rule as [[Managed.use]], so the fill failure stays attached instead
    * of being replaced.
    */
  private[scalacv] def produce(operation: String)(fill: Mat => Unit): Managed[Mat] =
    produceWith(operation)(fill)._1

  /** [[produce]] for a native call that also returns a value — `Imgproc.threshold`'s computed `double` —
    * handed back beside the owned destination. Same allocation, release-on-failure and error naming as
    * [[produce]].
    */
  private[scalacv] def produceWith[A](operation: String)(fill: Mat => A): (Managed[Mat], A) =
    val dst = Cv.orThrow(operation)(Mat())
    Cleanup.releasingOnFailure(dst.release()):
      val computed = Cv.orThrow(operation)(fill(dst))
      (Managed(dst), computed)

  /** Allocates with `allocate`, then writes with `fill`, both under [[Cv.orThrow]] naming `operation`: the
    * Mat is released if `fill` throws, and handed back filled otherwise. Between a bare allocation and the
    * caller taking ownership nobody frees it — the varargs `MatOf*` constructors call `create` before the
    * copy — so a throwing fill would otherwise strand a native buffer no one ever saw. A throwing release
    * follows the same precedence as [[produce]].
    */
  private[scalacv] def fillNative[M <: Mat](operation: String)(allocate: => M)(fill: M => Unit): M =
    val mat = Cv.orThrow(operation)(allocate)
    Cleanup.releasingOnFailure(mat.release()):
      Cv.orThrow(operation)(fill(mat))
      mat

  /** An owned deep copy of `src`, which stays borrowed. The clone runs under [[Cv.orThrow]], so a native
    * allocation failure surfaces as [[CvError.NativeCall]] naming `operation`, as every other op's does.
    */
  private[scalacv] def cloneOwned(operation: String, src: Mat)(using Releasable[Mat]): Managed[Mat] =
    ownedCopy(operation)(src.clone())

  /** [[cloneOwned]] for a streamed frame: the per-frame escape from the borrowing contract. */
  private[scalacv] def cloneOwned(operation: String, src: BorrowedMat)(using Releasable[Mat]): Managed[Mat] =
    ownedCopy(operation)(src.clone())

  private def ownedCopy(operation: String)(copy: => Mat)(using Releasable[Mat]): Managed[Mat] =
    Managed(Cv.orThrow(operation)(copy))

  /** A single-channel greyscale version of `mat`, owned by the caller.
    *
    * Almost every algorithm that is not about colour — corner detection, optical flow, stereo matching, ORB,
    * template differencing, chessboard detection, deskewing — starts by reducing to one channel, and each has
    * to cope with being handed an image that is *already* one channel. This is that step, in one place: it
    * used to be copied verbatim into seven files, which is seven chances for one of them to drift on the
    * question below and no way to notice.
    *
    * The question is what to do when the input is already grey, and the answer is **clone**, not "hand the
    * receiver back". Every op in Ops.scala returns a Mat the caller owns and must release; a `Managed`
    * wrapping the borrowed receiver would look identical at the call site and would free an image belonging
    * to someone else the moment the `use` block ended — a caller's frame, a detector's input. One extra copy
    * on an already-grey image is the price of a uniform ownership rule, and the alternative is a
    * use-after-free that only appears on greyscale input.
    *
    * `channels >= 3` rather than `== 3`: a BGRA frame converts through the same `BGR2GRAY`, which ignores the
    * fourth channel.
    *
    * A 2-channel Mat is neither already grey nor convertible — `BGR2GRAY` on it aborts in native code — so it
    * is rejected up front with `IllegalArgumentException`, the same named-precondition treatment
    * [[Preconditions.requireOddKernel]] gives a bad kernel.
    */
  private[scalacv] def grayscale(mat: Mat): Managed[Mat] =
    requireGrayscalable(mat)
    if mat.channels >= 3 then mat.cvtColor(ColorConversion.BgrToGray) else cloneOwned("grayscale", mat)

  /** Lends `f` a greyscale view of `mat` for the duration of the call, without the clone [[grayscale]] pays
    * on an already-grey input: a 1-channel `mat` is passed as it is, anything else is converted into a
    * temporary Mat freed when `f` returns. `mat` stays borrowed.
    *
    * Because `f` may be handed the caller's own Mat, it **must not retain or write its argument** — read-only
    * consumers (corner detection, optical flow, ORB, stereo matching) only. Same channel precondition as
    * [[grayscale]].
    */
  private[scalacv] def withGrayscale[A](mat: Mat)(f: Mat => A): A =
    requireGrayscalable(mat)
    if mat.channels == 1 then f(mat) else mat.cvtColor(ColorConversion.BgrToGray).use(f)

  private def requireGrayscalable(mat: Mat): Unit =
    require(
      mat.channels == 1 || mat.channels >= 3,
      s"grayscale needs a 1-channel or 3+-channel image, got ${mat.channels} channels — a 2-channel " +
        "Mat has no greyscale conversion"
    )

  /** Sets every pixel of `mat` to `value`, in place. `mat` stays borrowed.
    *
    * Use this instead of a bare `setTo`: OpenCV's Java `setTo` returns a new Mat header with its own refcount
    * on the same data, so the buffer outlives the owner's `release()` until the GC finalises that header.
    * This releases the returned header at once.
    */
  private[scalacv] def fill(mat: Mat, value: CvScalar): Unit =
    mat.setTo(value).release()

  /** [[fill]] restricted to the pixels where `mask` is non-zero. Both Mats stay borrowed. */
  private[scalacv] def fill(mat: Mat, value: CvScalar, mask: Mat): Unit =
    mat.setTo(value, mask).release()

  /** Reads the top-left `r`×`c` block of a `CV_64F` Mat into plain Scala rows — for lifting a small solver
    * result (a rotation, a camera matrix) out of native memory into immutable data. The Mat is borrowed.
    */
  private[scalacv] def readMatrix(mat: Mat, r: Int, c: Int): Seq[Seq[Double]] =
    (0 until r).map(i => (0 until c).map(j => mat.get(i, j)(0)))

  /** Reads the first `r` entries of a `CV_64F` column vector into a plain Scala `Seq` — the companion to
    * [[readMatrix]] for a translation or similar single-column result. The Mat is borrowed.
    */
  private[scalacv] def readColumn(mat: Mat, r: Int): Seq[Double] =
    (0 until r).map(i => mat.get(i, 0)(0))

  /** The bounding boxes of the blobs in a binary mask (`CV_8UC1`, 0/255), boxes smaller than `minArea`
    * dropped, largest first. The shared tail of every foreground-mask pipeline (motion, screen diff, obstacle
    * detection): find the contours, box them, filter, sort. The mask is borrowed; the result is plain data.
    * The *cleanup* step in front of this (dilate, open or close, and at what radius) is deliberately left to
    * the caller — those are different operations chosen per pipeline, not drift.
    */
  private[scalacv] def blobs(mask: Mat, minArea: Int): Seq[Rect] =
    val boxes = decodeContours(mask, ContourRetrieval.External, ContourApproximation.Simple): contour =>
      Rect.from(Cv.orThrow("boundingRect")(Imgproc.boundingRect(contour)))
    boxes.filter(_.area >= minArea).sortBy(-_.area)

  /** The inverse of [[readColumn]]: `values` as a caller-owned `n`×1 `CV_64F` Mat, for handing a small vector
    * — a Rodrigues rotation, a translation — back to a native solver.
    *
    * Built through [[fillNative]], so a throwing `put` releases the fresh Mat instead of stranding it, and
    * both steps report as `"Mats.column"`.
    */
  private[scalacv] def column(values: Seq[Double]): Mat =
    require(values.nonEmpty, "a column Mat needs at least one value")
    fillNative("Mats.column")(Mat(values.size, 1, CvType.CV_64F))(_.put(0, 0, values*): Unit)

  /** Binary-compatible forwarder for [[Preconditions.requireOddKernel]] /
    * [[Preconditions.requireOddKernelOrSigmaDerived]].
    */
  private[scalacv] def requireKernel(op: String, kernel: Size, allowZero: Boolean): Unit =
    if allowZero then Preconditions.requireOddKernelOrSigmaDerived(op, kernel)
    else Preconditions.requireOddKernel(op, kernel)

  /** Binary-compatible forwarder for [[Preconditions.require8Bit3Channel]]. */
  private[scalacv] def require8Bit3Channel(op: String, mat: Mat): Unit =
    Preconditions.require8Bit3Channel(op, mat)
