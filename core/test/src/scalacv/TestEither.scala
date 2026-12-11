package scalacv

/** Unwraps a test's expected `Right`, failing the test on `Left` with the error kept as the cause.
  *
  * `fail(e.getMessage)` drops the error's type and stack, and `toOption.get` drops it entirely; `orFail`
  * keeps both, so a red test reports which `CvError` case fired and where.
  */
object TestEither:

  extension [E <: Throwable, A](result: Either[E, A])
    /** The `Right` value; a `Left` fails the test at the caller's location, with the error as the cause. */
    def orFail(using loc: munit.Location): A =
      result.fold(e => throw new munit.FailException(String.valueOf(e.getMessage), e, loc), identity)

    /** The `Left` error; a `Right` fails the test at the caller's location, closing the value first when it
      * is `AutoCloseable` so a wrongly successful load does not leak its native handle.
      */
    def leftOrFail(using loc: munit.Location): E =
      result.fold(
        identity,
        value =>
          value match
            case closeable: AutoCloseable => closeable.close()
            case _ => ()
          throw new munit.FailException(s"expected a Left, got Right($value)", loc)
      )

  extension [A](value: Option[A])
    /** The `Some` value; `None` fails the test at the caller's location, naming the missing `what`. */
    def orFail(what: => String)(using loc: munit.Location): A =
      value.getOrElse(throw new munit.FailException(s"expected $what, got None", loc))
