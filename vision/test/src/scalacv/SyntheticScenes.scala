package scalacv

import scala.util.Random

import scalacv.vision.{Navigator, Steering}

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

  /** A single-channel disparity map whose left, centre and right thirds are flat bands of the given nearness
    * (`0`…`255`, brighter = nearer). The right band takes the columns left over from the thirds.
    */
  def disparity(left: Int, centre: Int, right: Int, width: Int = 300, height: Int = 120): Image =
    val third = width / 3
    Image
      .blank(width, height, Scalar(0), channels = 1)
      .drawRects(Seq(Rect(0, 0, third, height)), Scalar(left.toDouble), Thickness.Filled)
      .drawRects(Seq(Rect(third, 0, third, height)), Scalar(centre.toDouble), Thickness.Filled)
      .drawRects(Seq(Rect(third * 2, 0, width - third * 2, height)), Scalar(right.toDouble), Thickness.Filled)

  /** What [[Navigator.steer]], at its default thresholds, decides for a [[disparity]] map of these bands. */
  def steering(left: Int, centre: Int, right: Int): Steering =
    val map = disparity(left, centre, right)
    try Navigator.steer(map).steering
    finally map.close()

  /** A distinct 220x180 textured "place" per `seed`: `blocks` white blocks at a seeded random layout, so the
    * same seed renders the same scene (a revisit) and different seeds render different ones.
    */
  def place(seed: Int, blocks: Int): Image =
    val rnd = new Random(seed)
    val layout = Seq.fill(blocks)(
      Rect(10 + rnd.nextInt(170), 10 + rnd.nextInt(130), 18 + rnd.nextInt(16), 18 + rnd.nextInt(16))
    )
    Image.blank(220, 180, Scalar(30, 30, 30)).drawRects(layout, Scalar.White, Thickness.Filled)
