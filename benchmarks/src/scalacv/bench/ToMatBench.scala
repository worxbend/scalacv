package scalacv.bench

import java.awt.Color as AwtColor
import java.awt.image.BufferedImage

import scala.util.Using

import scalacv.*

/** Benchmarks [[Image.fromBufferedImage]] (i.e. `Interop.toMat`) — the path for pulling an AWT/Swing/ ImageIO
  * frame into OpenCV. The common source type is `TYPE_3BYTE_BGR` (what `toBufferedImage` emits, and what many
  * ImageIO JPEG reads produce); a `TYPE_INT_ARGB` source exercises the general redraw path.
  *
  * Run: `./mill benchmarks.runMain scalacv.bench.ToMatBench`
  */
object ToMatBench:

  private def bgr(w: Int, h: Int): BufferedImage =
    val bi = BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR)
    val g = bi.getGraphics
    try
      g.setColor(AwtColor(30, 60, 200))
      g.fillRect(0, 0, w, h)
      g.setColor(AwtColor(200, 150, 100))
      g.drawLine(0, 0, w, h)
    finally g.dispose()
    bi

  private def argb(w: Int, h: Int): BufferedImage =
    val src = bgr(w, h)
    val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
    val g = out.getGraphics
    try g.drawImage(src, 0, 0, null)
    finally g.dispose()
    out

  /** The source image types under test, by label, each built at a given width and height. */
  private val Sources: Seq[(String, (Int, Int) => BufferedImage)] =
    Seq("3BYTE_BGR" -> bgr, "INT_ARGB" -> argb)

  def main(args: Array[String]): Unit =
    OpenCv.load()

    val sizes = BenchImages.StandardSizes

    // Correctness: hash the resulting Mat so before/after is provably pixel-exact.
    println("=== fromBufferedImage output hashes (must be identical before/after) ===")
    for (w, h) <- sizes; (name, mk) <- Sources do
      Using.resource(Image.fromBufferedImage(mk(w, h))): img =>
        println(f"${w}x$h%-9s $name%-10s hash=${PixelHash.of(img.mat)}%d")

    val results =
      for
        (w, h) <- sizes
        (name, mk) <- Sources
      yield
        val src = mk(w, h)
        val iters = Bench.iterationsFor(w, uhd = 500, fhd = 2000, vga = 8000)
        Bench.measure(f"fromBufferedImage ${w}x$h $name", warmup = iters / 3, iterations = iters):
          val img = Image.fromBufferedImage(src)
          try Bench.blackhole(img.width)
          finally img.close()

    Bench.report("fromBufferedImage", results)
