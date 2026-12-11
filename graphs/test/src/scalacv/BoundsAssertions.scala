package scalacv

import scalacv.graphs.Bounds

/** Edge-by-edge `Bounds` comparison for suites whose geometry is computed in floating point. */
object BoundsAssertions:

  /** Asserts each edge of `actual` is within `tolerance` of the same edge of `expected`. */
  def assertBoundsNear(actual: Bounds, expected: Bounds, tolerance: Double = 1e-9)(using
      munit.Location
  ): Unit =
    munit.Assertions.assertEqualsDouble(actual.minX, expected.minX, tolerance, "minX")
    munit.Assertions.assertEqualsDouble(actual.minY, expected.minY, tolerance, "minY")
    munit.Assertions.assertEqualsDouble(actual.maxX, expected.maxX, tolerance, "maxX")
    munit.Assertions.assertEqualsDouble(actual.maxY, expected.maxY, tolerance, "maxY")
