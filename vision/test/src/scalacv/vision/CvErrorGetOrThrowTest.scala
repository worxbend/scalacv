package scalacv.vision

import scalacv.CvError

/** `getOrThrow` on `Either[CvError, A]`, called from outside package `scalacv` with no import of the
  * extension itself: it must resolve through `CvError`'s companion, the implicit scope of the `Either`'s type
  * argument.
  */
class CvErrorGetOrThrowTest extends munit.FunSuite:

  test("getOrThrow returns the Right value"):
    val result: Either[CvError, Int] = Right(1)
    assertEquals(result.getOrThrow, 1)

  test("getOrThrow rethrows the Left error as the same instance"):
    val error = CvError.LoadFailed("model.onnx", "missing")
    val result: Either[CvError, Int] = Left(error)
    val thrown = intercept[CvError.LoadFailed](result.getOrThrow)
    assert(thrown eq error, s"expected the same instance, got $thrown")
