package scalacv

import org.opencv.core.CvException

import scalacv.TestEither.leftOrFail

/** The error policy of [[Cv.attempt]]: OpenCV's JNI shim throws a bare `java.lang.Exception` for failures
  * that are not `cv::Exception` (std::bad_alloc, std::out_of_range, unknown). Those must be captured as
  * `CvError.NativeCall`, as must `CvException`; a thrown [[CvError]] comes back as it is; genuine programmer
  * errors thrown as subclasses must still propagate. [[Cv.orThrow]] rethrows what `attempt` captures and
  * passes a successful value through.
  */
class CvTest extends munit.FunSuite:

  test("attempt wraps a bare java.lang.Exception as CvError.NativeCall"):
    val result = Cv.attempt("op")(throw new java.lang.Exception("boom"))
    result.leftOrFail match
      case CvError.NativeCall(operation, _) => assertEquals(operation, "op")
      case other => fail(s"expected NativeCall, got $other", other)

  test("attempt lets Exception subclasses propagate as programmer errors"):
    intercept[IllegalArgumentException](Cv.attempt("op")(throw new IllegalArgumentException("x")))

  test("NativeCall names the cause class when it carries no message"):
    val e = CvError.NativeCall("op", new java.lang.Exception())
    assert(e.getMessage.contains("java.lang.Exception"), e.getMessage)
    assert(!e.getMessage.contains("null"), e.getMessage)

  test("attempt wraps a CvException as CvError.NativeCall keeping the same exception as cause"):
    val native = new CvException("cv::Exception")
    assertEquals(Cv.attempt("op")(throw native).leftOrFail, CvError.NativeCall("op", native))

  test("attempt returns a thrown CvError as the same instance"):
    val error = CvError.CalibrationFailed("degenerate")
    assert(Cv.attempt("op")(throw error).leftOrFail eq error)

  test("attempt lets IllegalStateException propagate"):
    val bug = new IllegalStateException("bug")
    val thrown = intercept[IllegalStateException](Cv.attempt("op")(throw bug))
    assert(thrown eq bug)

  test("orThrow rethrows a native failure as NativeCall naming the operation"):
    val thrown = intercept[CvError.NativeCall](Cv.orThrow("op")(throw new java.lang.Exception("boom")))
    assertEquals(thrown.operation, "op")

  test("orThrow returns the body's value on success"):
    assertEquals(Cv.orThrow("op")(7), 7)
