package scalacv.vision

import scalacv.CvError
import scalacv.TestEither.leftOrFail

/** [[internal.NativeFactory]]: a value passes through, a native failure or a null result is a `Left`. */
class NativeFactoryTest extends munit.FunSuite:

  test("a created object is returned as Right"):
    val made = new Object
    assertEquals(internal.NativeFactory.create("op", "missing")(made), Right(made))

  test("a null result is a NativeCall naming the operation, with the missing detail as cause"):
    internal.NativeFactory.create[Object]("creating a thing", "no thing in this build")(null).leftOrFail match
      case CvError.NativeCall(operation, cause) =>
        assertEquals(operation, "creating a thing")
        assert(cause.isInstanceOf[IllegalStateException])
        assertEquals(cause.getMessage, "no thing in this build")
      case other => fail(s"expected a NativeCall, got $other", other)

  test("an OpenCV failure is a NativeCall naming the operation, with the failure as cause"):
    val failure = new Exception("native")
    internal.NativeFactory.create[Object]("op", "missing")(throw failure).leftOrFail match
      case CvError.NativeCall(operation, cause) =>
        assertEquals(operation, "op")
        assert(cause eq failure, s"the cause should be the thrown failure, got $cause")
      case other => fail(s"expected a NativeCall, got $other", other)
