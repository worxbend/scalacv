package scalacv.bench

import scala.util.Using

import scalacv.*
import scalacv.graphs.*

/** Sizes the `Graphics.alpha` overhead: the delta between drawing the same small rectangle translucent vs
  * opaque, onto a blank of each size.
  *
  * This bench measured the translucent-vs-opaque overhead that motivated the ROI blend: translucent shapes
  * used to clone and `addWeighted` the whole Mat, so the tax scaled with the canvas. They now save and blend
  * only the shape's bounding box. See "Translucent shapes now cost what opaque ones cost" in
  * docs/mdoc/benchmark-results.md for the before and after numbers.
  *
  * Run: `./mill benchmarks.runMain scalacv.bench.GraphicsAlphaBench`
  */
object GraphicsAlphaBench:

  def main(args: Array[String]): Unit =
    OpenCv.load()

    val sizes = BenchImages.StandardSizes
    // A small shape relative to the canvas — the case the full-image clone punishes hardest.
    def shape(alpha: Int): Picture =
      Picture.rectangle(Rect(20, 20, 60, 40)).fillColor(Color.Orange.withAlpha(alpha)).noStroke

    val results =
      for
        (w, h) <- sizes
        (name, a) <- Seq("opaque" -> 255, "translucent" -> 128)
      yield
        val iters = Bench.iterationsFor(w, uhd = 800, fhd = 2500, vga = 8000)
        val pic = shape(a)
        Bench.measure(f"draw $name%-11s ${w}x$h", warmup = iters / 3, iterations = iters):
          Using.resource(Image.blank(w, h, Color.DarkGray.toBgrScalar).draw(pic))(img =>
            Bench.blackhole(img.width)
          )

    Bench.report("Graphics.alpha overhead (small shape, growing canvas)", results)
