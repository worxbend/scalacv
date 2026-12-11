package scalacv.bench

import java.awt.image.{BufferedImage, DataBufferByte}
import java.util.Arrays

import scala.util.Using

import org.opencv.core.CvType

import scalacv.*

/** Benchmarks [[Image.toBufferedImage]] — the per-frame path for on-screen display and notebook rendering.
  * Parameterised over size × channel count (1/3/4). Also prints a content hash of the output so the
  * before/after regression is provably pixel-exact.
  *
  * Run: `./mill benchmarks.runMain scalacv.bench.ToBufferedImageBench`
  */
object ToBufferedImageBench:

  /** The backing bytes of an 8-bit `img`; every image `toBufferedImage` returns here is byte-backed. */
  private def pixels(img: BufferedImage): Array[Byte] =
    img.getRaster.getDataBuffer match
      case bytes: DataBufferByte => bytes.getData
      case other =>
        throw IllegalStateException(
          s"expected a byte-backed raster for BufferedImage type ${img.getType}, got ${other.getClass.getName}"
        )

  private def hashOf(img: BufferedImage): Long = Arrays.hashCode(pixels(img)).toLong

  /** A deterministic 8-bit image with `channels` channels, owned by the caller. */
  private def fixture(width: Int, height: Int, channels: Int): Image =
    Image.wrap(Managed(BenchImages.filled(width, height, CvType.makeType(CvType.CV_8U, channels))))

  def main(args: Array[String]): Unit =
    OpenCv.load()

    val sizes = BenchImages.StandardSizes
    val channels = Seq(1, 3, 4)

    // Correctness: print a hash per (size, channels) so before/after can be diffed by eye and in CI.
    println("=== toBufferedImage output hashes (must be identical before/after) ===")
    for (w, h) <- sizes; ch <- channels do
      Using.resource(fixture(w, h, ch)): img =>
        println(f"${w}x$h%-9s ch=$ch  hash=${hashOf(img.toBufferedImage)}%d")

    val results =
      for (w, h) <- sizes; ch <- channels yield
        // Warmup/iteration counts scale down for the big frames so the run stays a few seconds.
        val iters = Bench.iterationsFor(w, uhd = 400, fhd = 1500, vga = 6000)
        Using.resource(fixture(w, h, ch)): img =>
          Bench.measure(f"toBufferedImage ${w}x$h ch=$ch", warmup = iters / 3, iterations = iters):
            Bench.blackhole(pixels(img.toBufferedImage))

    Bench.report("toBufferedImage", results)
