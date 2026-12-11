package scalacv

/** Pixel reads for suites that assert on rendered canvases. */
object Pixels:

  /** BGR pixel at (x, y). */
  def px(img: Image, x: Int, y: Int): Array[Double] = img.mat.get(y, x)
