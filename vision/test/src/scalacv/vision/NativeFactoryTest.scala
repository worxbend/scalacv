package scalacv.vision

import scalacv.TestEither.leftOrFail
import scalacv.{CvError, Releasable}

/** [[internal.NativeFactory]]: a value passes through, a native failure or a null result is a `Left` (thrown
  * by `createOrThrow`), and `managed` owns what it creates.
  */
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

  test("createOrThrow throws a null result as a NativeCall naming the operation"):
    val e = intercept[CvError.NativeCall](internal.NativeFactory.createOrThrow[Object]("op", "missing")(null))
    assertEquals(e.operation, "op")
    assertEquals(e.cause.getMessage, "missing")

  test("createOrThrow surfaces an OpenCV failure as a NativeCall caused by the original"):
    val failure = new Exception("native")
    val e = intercept[CvError.NativeCall](
      internal.NativeFactory.createOrThrow[Object]("op", "missing")(throw failure)
    )
    assertEquals(e.operation, "op")
    assert(e.cause eq failure, s"the cause should be the thrown failure, got ${e.cause}")

  test("managed owns the created object and releases it exactly once"):
    final class Native
    var releases = 0
    given Releasable[Native] = _ => releases += 1
    val handle = internal.NativeFactory.managed("op", "missing")(Native())
    assertEquals(releases, 0, "a freshly created object is not released")
    handle.close()
    handle.close()
    assertEquals(releases, 1)
