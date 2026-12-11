package scalacv

/** Rectangle fixtures for the pure-geometry suites. */
object Rects:

  /** The set of pixel cells `r` covers: the brute-force oracle a clip or an IoU is checked against. Small
    * boxes only.
    */
  def pixels(r: Rect): Set[(Int, Int)] =
    (for
      x <- r.x until r.x + r.width
      y <- r.y until r.y + r.height
    yield (x, y)).toSet
