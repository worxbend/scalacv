package scalacv

/** Pixel reads for suites that assert on rendered canvases. */
object Pixels:

  /** BGR pixel at (x, y). */
  def px(img: Image, x: Int, y: Int): Array[Double] = img.mat.get(y, x)

  /** Whether any (x, y) of `img` satisfies `p`, stopping at the first that does. */
  def exists(img: Image)(p: (Int, Int) => Boolean): Boolean = coordinates(img).exists(p.tupled)

  /** How many (x, y) of `img` satisfy `p`. */
  def count(img: Image)(p: (Int, Int) => Boolean): Int = coordinates(img).count(p.tupled)

  /** Every (x, y) of `img`, row by row, without materialising them. */
  private def coordinates(img: Image): Iterator[(Int, Int)] =
    for
      y <- Iterator.range(0, img.height)
      x <- Iterator.range(0, img.width)
    yield (x, y)
