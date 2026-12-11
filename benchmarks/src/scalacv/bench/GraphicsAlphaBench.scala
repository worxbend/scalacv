package scalacv.bench

import scala.util.Using

import scalacv.*
import scalacv.graphs.*

/** Sizes the `Graphics.alpha` overhead: a translucent shape clones the whole Mat and `addWeighted`s the whole
  * Mat, regardless of how small the shape is; an opaque shape draws straight in. The delta between drawing
  * the same small rectangle translucent vs opaque, onto a blank of each size, is the alpha tax — and if it
  * scales with image size (not shape size) it is the waste an ROI blend would remove.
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
