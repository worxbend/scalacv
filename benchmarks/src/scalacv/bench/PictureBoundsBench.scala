package scalacv.bench

import scalacv.*
import scalacv.graphs.*

/** Measures the cost of building a row of N shapes by folding `beside` (each step recomputes `bounds`, so the
  * fold is O(n²)), timed for growing N together with a final `bounds` call. These numbers settled the
  * question in favour of batch `PictureLayout.row` / `column` over memoizing `bounds`; see "Batch layout
  * instead of bounds memoization" (`#known-headroom-deliberately-left-in-place`) in
  * `docs/mdoc/benchmark-results.md`.
  *
  * Run: `./mill benchmarks.runMain scalacv.bench.PictureBoundsBench`
  */
object PictureBoundsBench:

  def main(args: Array[String]): Unit =
    OpenCv.load()

    val counts = Seq(50, 100, 200, 400)
    val shapes = (0 until counts.max).map(i => Picture.circle(Point(0, 0), 5 + (i % 7))).toVector

    val results =
      for n <- counts yield
        val row = shapes.take(n)
        Bench.measure(f"beside-fold row n=$n%-4d (build + bounds)", warmup = 200, iterations = 1500):
          val pic = row.reduceLeft((acc, p) => acc.beside(p))
          Bench.blackhole(pic.bounds.hashCode)

    Bench.report("Picture layout O(n^2) check", results)
