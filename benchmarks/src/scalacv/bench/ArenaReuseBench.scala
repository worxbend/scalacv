package scalacv.bench

import org.opencv.core.{Mat, Size as CvSize}
import org.opencv.imgproc.Imgproc

import scalacv.*

/** Sizes the per-frame destination-allocation cost — the arena question recorded under "Measured and
  * rejected: per-frame destination reuse" in `docs/mdoc/benchmark-results.md`. Runs the canonical
  * `gray -> blur -> canny` preprocessing chain two ways on the same frame, per "frame":
  *
  *   - `chain` — the pure API: every stage allocates a fresh destination Mat (Mats.chain / Ops), the current
  *     per-frame behaviour;
  *   - `reuse` — three preallocated destination Mats reused across frames (OpenCV's `create` is a no-op when
  *     dims/type match), i.e. what an opt-in scratch-arena pipeline would do.
  *
  * Both produce bit-identical output (verified by hash), so the delta is exactly the cost of the per-frame
  * allocation + free. That delta is why the arena was not built.
  *
  * Run: `./mill benchmarks.runMain scalacv.bench.ArenaReuseBench`
  */
object ArenaReuseBench:

  /** Gaussian kernel side, in pixels, shared by both paths. */
  private val KernelSide = 5
  private val CannyLow = 50.0
  private val CannyHigh = 150.0
  private val CvKernel = CvSize(KernelSide, KernelSide) // a plain JVM value: no native handle to free

  /** The pure API: every stage allocates a fresh destination. */
  private def chainOut(frame: Mat): Managed[Mat] =
    Mats.chain(frame)(
      _.cvtColor(ColorConversion.BgrToGray),
      _.gaussianBlur(Size(KernelSide, KernelSide)),
      _.canny(CannyLow, CannyHigh)
    )

  /** The arena shape: the same chain written into the caller's preallocated `g`, `b` and `e`. */
  private def reuseInto(frame: Mat, g: Mat, b: Mat, e: Mat): Unit =
    Imgproc.cvtColor(frame, g, Imgproc.COLOR_BGR2GRAY)
    Imgproc.GaussianBlur(g, b, CvKernel, 0)
    Imgproc.Canny(b, e, CannyLow, CannyHigh)

  /** Three scope-owned empty destination Mats for [[reuseInto]]. */
  private def scratchTriple(own: Managed.Scope): (Mat, Mat, Mat) =
    (own(Mat()), own(Mat()), own(Mat()))

  /** Proves both paths produce bit-identical output on a `width` x `height` scene, printing both hashes.
    *
    * @throws IllegalArgumentException
    *   when the hashes differ, so a timing of two different computations is never reported.
    */
  private[bench] def verifyEquivalence(width: Int, height: Int): Unit =
    // Every fixture Mat is scope-owned from the moment it exists, so a throwing stage frees all of them.
    Managed.scope: own =>
      val frame = own(BenchImages.scene(width, height))
      val (g, b, e) = scratchTriple(own)
      val chained = own.adopt(chainOut(frame))
      reuseInto(frame, g, b, e)
      val chainHash = PixelHash.of(chained)
      val reuseHash = PixelHash.of(e)
      println(f"${width}x$height%-9s chain=$chainHash  reuse=$reuseHash")
      require(chainHash == reuseHash, s"chain and reuse outputs differ at ${width}x$height")

  def main(args: Array[String]): Unit =
    OpenCv.load()

    val sizes = BenchImages.StandardSizes

    println("=== gray->blur->canny output hashes (chain vs reuse; must match) ===")
    for (w, h) <- sizes do verifyEquivalence(w, h)

    val results =
      for (w, h) <- sizes yield Managed.scope: own =>
        val frame = own(BenchImages.scene(w, h))
        val iters = Bench.iterationsFor(w, uhd = 300, fhd = 1200, vga = 4000)
        // Fresh-allocation path (current pure API).
        val alloc = Bench.measure(f"chain(alloc) ${w}x$h", warmup = iters / 3, iterations = iters):
          chainOut(frame).release()
        // Reused-destination path (what an arena would do): allocate the three dsts once, reuse them.
        val (g, b, e) = scratchTriple(own)
        val reuse = Bench.measure(f"reuse(arena) ${w}x$h", warmup = iters / 3, iterations = iters):
          reuseInto(frame, g, b, e)
          Bench.blackhole(e.rows)
        (alloc, reuse)

    Bench.report(
      "per-frame allocation cost (per-frame destination reuse)",
      results.flatMap((alloc, reuse) => Seq(alloc, reuse))
    )
