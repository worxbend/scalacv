package scalacv.graphs

import java.lang.Double as JDouble

import scalacv.*

class PictureLayoutEnclosingTest extends munit.FunSuite:

  test("enclosing rejects empty sequences and computes bounds for singleton and List-backed points"):
    intercept[IllegalArgumentException](PictureLayout.enclosing(List.empty))
    assertEquals(PictureLayout.enclosing(List(Point(3, -4))), Bounds(3, -4, 3, -4))
    assertEquals(
      PictureLayout.enclosing(List(Point(1, 2), Point(-3, 5), Point(4, 0))),
      Bounds(-3, 0, 4, 5)
    )

  test("enclosing preserves IEEE-754 signed-zero and NaN semantics"):
    val signedZero = PictureLayout.enclosing(List(Point(0.0, -0.0), Point(-0.0, 0.0)))
    val negZeroBits = JDouble.doubleToRawLongBits(-0.0)
    val posZeroBits = JDouble.doubleToRawLongBits(0.0)
    assertEquals(JDouble.doubleToRawLongBits(signedZero.minX), negZeroBits)
    assertEquals(JDouble.doubleToRawLongBits(signedZero.minY), negZeroBits)
    assertEquals(JDouble.doubleToRawLongBits(signedZero.maxX), posZeroBits)
    assertEquals(JDouble.doubleToRawLongBits(signedZero.maxY), posZeroBits)

    val withNaN = PictureLayout.enclosing(List(Point(1.0, 2.0), Point(Double.NaN, 3.0)))
    assert(withNaN.minX.isNaN && withNaN.maxX.isNaN)
    assertEquals(withNaN.minY, 2.0)
    assertEquals(withNaN.maxY, 3.0)
