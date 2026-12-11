package scalacv.bench

import org.opencv.core.Mat

import scalacv.*

/** Isolates the wasted clone in `Motion.prepare`'s already-grey + blur branch. The old shape cloned the
  * borrowed grey frame and then blurred the clone (the blur allocates its own destination and only borrows,
  * so the clone was freed unused); the new shape blurs the borrowed frame directly.
  *
  * Both produce bit-identical output — verified by pixel hash — so this measures exactly the cost of the
  * removed clone on the per-frame motion path.
  *
  * Run: `./mill benchmarks.runMain scalacv.bench.GrayBlurCloneBench`
  */
object GrayBlurCloneBench:

  /** Consumes a timed run's output and frees it, so each shape pays the same blackhole and release. */
  private def consume(out: Managed[Mat]): Unit =
    try Bench.blackhole(out.get.rows)
    finally out.release()

  private val Side = Size(5, 5) // blurRadius = 2

  /** The two shapes under test, each producing its blurred output from the borrowed grey frame. */
  private val Shapes: Seq[(String, Mat => Managed[Mat])] = Seq(
    "clone+blur (old)" -> (g => Managed(g.clone()).pipe(_.gaussianBlur(Side))),
    "blur direct (new)" -> (g => g.gaussianBlur(Side))
  )

  def main(args: Array[String]): Unit =
    OpenCv.load()

    val sizes = BenchImages.StandardSizes.filter((w, _) => w < 3840)

    println("=== gray+blur output hashes (must be identical for both shapes) ===")
    // Scope-owned, so `cloned` is freed even when the `direct` blur throws.
    for (w, h) <- sizes do
      Managed.scope: own =>
        val g = own(BenchImages.gray(w, h))
        val Seq(cloned, direct) = Shapes.map((_, run) => own.adopt(run(g))): @unchecked
        val clonedHash = PixelHash.of(cloned)
        val directHash = PixelHash.of(direct)
        println(f"${w}x$h%-9s cloned=$clonedHash  direct=$directHash")
        require(clonedHash == directHash, s"clone+blur and blur outputs differ at ${w}x$h")

    val results =
      for
        (w, h) <- sizes
        (label, run) <- Shapes
      yield
        val iters = Bench.iterationsFor(w, uhd = 3000, fhd = 3000, vga = 8000)
        Managed.use(BenchImages.gray(w, h)): g =>
          Bench.measure(f"grayblur ${w}x$h $label", warmup = iters / 3, iterations = iters)(consume(run(g)))

    Bench.report("gray+blur clone elimination", results)
