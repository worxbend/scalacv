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

  def main(args: Array[String]): Unit =
    OpenCv.load()

    val sizes = Seq(640 -> 480, 1920 -> 1080)
    val side = Size(5, 5) // blurRadius = 2

    println("=== gray+blur output hashes (must be identical for both shapes) ===")
    // Scope-owned, so `cloned` is freed even when the `direct` blur throws.
    for (w, h) <- sizes do
      Managed.scope: own =>
        val g = own(BenchImages.gray(w, h))
        val cloned = own.adopt(Managed(g.clone()).pipe(_.gaussianBlur(side)))
        val direct = own.adopt(g.gaussianBlur(side))
        println(f"${w}x$h%-9s cloned=${PixelHash.of(cloned)}  direct=${PixelHash.of(direct)}")

    val results =
      for
        (w, h) <- sizes
        (label, run) <- Seq[(String, Mat => Unit)](
          "clone+blur (old)" -> (g => consume(Managed(g.clone()).pipe(_.gaussianBlur(side)))),
          "blur direct (new)" -> (g => consume(g.gaussianBlur(side)))
        )
      yield
        val iters = if w >= 1920 then 3000 else 8000
        Managed.use(BenchImages.gray(w, h)): g =>
          Bench.measure(f"grayblur ${w}x$h $label", warmup = iters / 3, iterations = iters)(run(g))

    Bench.report("gray+blur clone elimination", results)
