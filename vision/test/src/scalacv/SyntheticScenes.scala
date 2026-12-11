package scalacv

/** Synthetic images shared by the vision tests, so the feature and navigation suites agree on one scene. */
object SyntheticScenes:

  /** A 220x180 textured scene (four white blocks on dark) whose blocks are offset by `(ox, oy)` — a
    * controllable camera shift for tracking and matching.
    */
  def fourBlocks(ox: Int, oy: Int): Image =
    Image
      .blank(220, 180, Scalar(30, 30, 30))
      .drawRects(
        Seq(
          Rect(30 + ox, 30 + oy, 26, 26),
          Rect(130 + ox, 40 + oy, 30, 22),
          Rect(70 + ox, 110 + oy, 22, 34),
          Rect(150 + ox, 120 + oy, 26, 26)
        ),
        Scalar.White,
        Thickness.Filled
      )
