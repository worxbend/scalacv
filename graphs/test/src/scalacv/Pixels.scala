package scalacv

import org.opencv.core.Core

/** Pixel reads for suites that assert on rendered canvases. */
object Pixels:

  /** BGR pixel at (x, y). */
  def px(img: Image, x: Int, y: Int): Array[Double] = img.mat.get(y, x)

  /** Whether any (x, y) of `img` satisfies `p`, stopping at the first that does. */
  def exists(img: Image)(p: (Int, Int) => Boolean): Boolean = coordinates(img).exists(p.tupled)

  /** How many (x, y) of `img` satisfy `p`. */
  def count(img: Image)(p: (Int, Int) => Boolean): Int = coordinates(img).count(p.tupled)

  /** Asserts `actual` has the shape of `expected` and no pixel differs, naming the largest difference. */
  def assertIdentical(actual: Image, expected: Image)(using munit.Location): Unit =
    munit.Assertions.assertEquals(
      (actual.width, actual.height, actual.channels),
      (expected.width, expected.height, expected.channels),
      "(width, height, channels)"
    )
    val maxDifference = Core.norm(actual.mat, expected.mat, Core.NORM_INF)
    munit.Assertions.assertEquals(maxDifference, 0.0, s"max pixel difference $maxDifference")

  /** Every (x, y) of `img`, row by row, without materialising them. */
  private def coordinates(img: Image): Iterator[(Int, Int)] =
    for
      y <- Iterator.range(0, img.height)
      x <- Iterator.range(0, img.width)
    yield (x, y)
