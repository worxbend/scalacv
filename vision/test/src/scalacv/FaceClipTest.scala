package scalacv

import org.scalacheck.Gen
import org.scalacheck.Prop.forAll

import scalacv.Rejects.rejects
import scalacv.TestEither.orFail

/** `Face.clippedBox`: the frame clip built on `Rect.intersect`. What it computes is pure `Rect` geometry, so
  * these cases want neither the natives nor the downloaded YuNet model; the half-open case is the off-by-one
  * this suite exists to pin, and the property checks every small box against a pixel-set oracle.
  */
class FaceClipTest extends munit.ScalaCheckSuite:

  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(25)

  test("Face.clippedBox trims a box that hangs off each of the four edges"):
    assertEquals(Faces.at(Rect(-7, 12, 96, 96)).clippedBox(640, 480), Some(Rect(0, 12, 89, 96)))
    assertEquals(Faces.at(Rect(12, -7, 96, 96)).clippedBox(640, 480), Some(Rect(12, 0, 96, 89)))
    assertEquals(Faces.at(Rect(600, 12, 96, 96)).clippedBox(640, 480), Some(Rect(600, 12, 40, 96)))
    assertEquals(Faces.at(Rect(12, 400, 96, 96)).clippedBox(640, 480), Some(Rect(12, 400, 96, 80)))

  test("Face.clippedBox leaves a box that already fits alone, and clamps one that swallows the frame"):
    val inside = Rect(10, 20, 40, 30)
    assertEquals(Faces.at(inside).clippedBox(640, 480), Some(inside))
    assertEquals(Faces.at(Rect(0, 0, 640, 480)).clippedBox(640, 480), Some(Rect(0, 0, 640, 480)))
    assertEquals(Faces.at(Rect(-100, -100, 1000, 1000)).clippedBox(640, 480), Some(Rect(0, 0, 640, 480)))

  test("Face.clippedBox is half-open, so a box that only touches an edge does not overlap"):
    // A 10-wide frame encloses columns 0..9, so a box starting at x = 10 shares no pixel with it. An
    // inclusive comparison would answer Some(Rect(10, 0, 0, 10)) — which `Rect` accepts and `Mat.submat`
    // then throws on, which is why an empty overlap has to be None rather than a zero-extent rectangle.
    assertEquals(Faces.at(Rect(10, 0, 10, 10)).clippedBox(10, 10), None)
    assertEquals(Faces.at(Rect(0, 10, 10, 10)).clippedBox(10, 10), None)
    assertEquals(Faces.at(Rect(-10, 0, 10, 10)).clippedBox(10, 10), None)
    assertEquals(Faces.at(Rect(-50, -50, 10, 10)).clippedBox(640, 480), None)

  test("Face.clippedBox always answers a rectangle Image.crop accepts"):
    val (fw, fh) = (640, 480)
    val offFrame = Seq(
      Rect(-7, 12, 96, 96),
      Rect(600, 470, 96, 96),
      Rect(-100, -100, 1000, 1000),
      Rect(0, 0, 640, 480)
    )
    offFrame.foreach: box =>
      val r = Faces.at(box).clippedBox(fw, fh).orFail(s"clippedBox for $box")
      // Image.crop's precondition, restated here so it can be checked without allocating an image.
      assert(
        r.x >= 0 && r.y >= 0 && r.x + r.width <= fw && r.y + r.height <= fh,
        s"$r is not inside ${fw}x$fh"
      )
      assert(r.width > 0 && r.height > 0, s"$r is empty, and submat throws on a zero-extent ROI")

  test("Face.clippedBox does not wrap on a box whose right edge overflows Int"):
    // The decode rounds the model's floats into Ints, so a degenerate detection can land Int.MaxValue in x
    // or width. In Int arithmetic `x + width` wraps negative, and a box far off the right edge then looks
    // like it overlaps the frame at column 0.
    assertEquals(Faces.at(Rect(Int.MaxValue - 10, 0, 96, 96)).clippedBox(640, 480), None)
    assertEquals(
      Faces.at(Rect(100, 100, Int.MaxValue, Int.MaxValue)).clippedBox(640, 480),
      Some(Rect(100, 100, 540, 380))
    )

  test("Face.clippedBox rejects a frame with a negative extent"):
    rejects("negative")(Faces.at(Rect(0, 0, 10, 10)).clippedBox(-1, 10))

  private val genBox: Gen[Rect] =
    for
      x <- Gen.choose(-15, 15)
      y <- Gen.choose(-15, 15)
      w <- Gen.choose(0, 20)
      h <- Gen.choose(0, 20)
    yield Rect(x, y, w, h)

  // `clippedBox` admits a zero-sized frame, so the generator does too.
  private val genFrame: Gen[(Int, Int)] =
    for
      w <- Gen.choose(0, 12)
      h <- Gen.choose(0, 12)
    yield (w, h)

  property("Face.clippedBox is the pixel intersection of box and frame, or None when that set is empty"):
    forAll(genBox, genFrame): (box, frame) =>
      val (w, h) = frame
      val expected = Rects.pixels(box).intersect(Rects.pixels(Rect(0, 0, w, h)))
      Faces.at(box).clippedBox(w, h) match
        case None => expected.isEmpty
        case Some(r) => r.width > 0 && r.height > 0 && Rects.pixels(r) == expected
