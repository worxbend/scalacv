package scalacv

/** Unwraps a test's expected `Right`, failing the test on `Left` with the error kept as the cause.
  *
  * `fail(e.getMessage)` drops the error's type and stack, and `toOption.get` drops it entirely; `orFail`
  * keeps both, so a red test reports which `CvError` case fired and where.
  */
object TestEither:

  import TestResources.closeIfCloseable

  extension [E <: Throwable, A](result: Either[E, A])
    /** The `Right` value; a `Left` fails the test at the caller's location, with the error as the cause. */
    def orFail(using loc: munit.Location): A =
      result.fold(e => throw new munit.FailException(String.valueOf(e.getMessage), e, loc), identity)

    /** The `Left` error; a `Right` fails the test at the caller's location, closing the value first when it
      * holds an `AutoCloseable` (see [[TestResources.closeIfCloseable]]) so a wrongly successful load does
      * not leak its native handle. A failing `close()` is suppressed on the test failure instead of masking
      * it.
      */
    def leftOrFail(using loc: munit.Location): E = leftOrFail("a Left")

    /** [[leftOrFail]], naming the expected failure `what` in the message a `Right` fails with. */
    def leftOrFail(what: => String)(using loc: munit.Location): E =
      result.fold(
        identity,
        value =>
          Cleanup.releasingAfter(closeIfCloseable(value)):
            throw new munit.FailException(s"expected $what, got Right($value)", loc)
      )

  extension [A](value: Option[A])
    /** The `Some` value; `None` fails the test at the caller's location, naming the missing `what`. */
    def orFail(what: => String)(using loc: munit.Location): A =
      value.getOrElse(throw new munit.FailException(s"expected $what, got None", loc))
