package scalacv.bench

import org.opencv.core.Mat

import scalacv.*

/** Isolates the wasted clone in the `MotionDetector.frameDifference` front end (`FrameDiff.prepare`)'s
  * already-grey + blur branch. The old shape cloned the borrowed grey frame and then blurred the clone (the
  * blur allocates its own destination and only borrows, so the clone was freed unused); the new shape blurs
  * the borrowed frame directly.
  *
  * Both produce bit-identical output — verified by pixel hash — so this measures exactly the cost of the
  * removed clone on the per-frame motion path.
  *
  * Run: `./mill benchmarks.runMain scalacv.bench.GrayBlurCloneBench`
  */
object GrayBlurCloneBench:

  /** Consumes a timed run's output and frees it, so each shape pays the same blackhole and release. */
  private def consume(out: Managed[Mat]): Unit =
    out.use(m => Bench.blackhole(m.rows))

  private val Side = Size(5, 5) // blurRadius = 2

  private val Iterations = Bench.FrameIterations(uhd = 3000, fhd = 3000, vga = 8000)

  /** The old shape: clone the borrowed grey frame, then blur the clone. */
  private val CloneThenBlur: Mat => Managed[Mat] = g => Managed(g.clone()).pipe(_.gaussianBlur(Side))

  /** The new shape: blur the borrowed grey frame directly. */
  private val BlurDirect: Mat => Managed[Mat] = g => g.gaussianBlur(Side)

  /** The two shapes under test, each producing its blurred output from the borrowed grey frame. */
  private val Shapes: Seq[(String, Mat => Managed[Mat])] = Seq(
    "clone+blur (old)" -> CloneThenBlur,
    "blur direct (new)" -> BlurDirect
  )

  /** Proves both shapes produce bit-identical output on a `width` x `height` grey frame, printing both
    * hashes.
    *
    * @throws IllegalArgumentException
    *   when the hashes differ, so a timing of two different computations is never reported.
    */
  private[bench] def verifyEquivalence(width: Int, height: Int): Unit =
    // Scope-owned, so `cloned` is freed even when the `direct` blur throws.
    Managed.scope: own =>
      val g = own(BenchImages.gray(width, height))
      val cloned = own.adopt(CloneThenBlur(g))
      val direct = own.adopt(BlurDirect(g))
      Bench.requireIdentical(
        s"${width}x$height",
        "cloned" -> PixelHash.of(cloned),
        "direct" -> PixelHash.of(direct)
      )

  def main(args: Array[String]): Unit =
    OpenCv.load()

    val sizes = BenchImages.BelowUhd

    println("=== gray+blur output hashes (must be identical for both shapes) ===")
    for size <- sizes do verifyEquivalence(size.width, size.height)

    val results =
      for
        FrameSize(w, h) <- sizes
        (label, run) <- Shapes
      yield Managed.use(BenchImages.gray(w, h)): g =>
        Bench.measureFrame(f"grayblur ${w}x$h $label", w, Iterations)(consume(run(g)))

    Bench.report("gray+blur clone elimination", results)
