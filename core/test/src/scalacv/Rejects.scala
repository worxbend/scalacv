package scalacv

import scala.reflect.ClassTag

/** Asserts a precondition rejection by what it says, not only by its type.
  *
  * A bare `intercept[IllegalArgumentException]` passes on any argument check anywhere along the call, even
  * one that fires for the wrong reason. `rejects` also pins a fragment of the message, so the test proves
  * which operation, parameter or value was refused. `interceptAny` covers the throwables munit's own
  * `intercept` cannot see.
  */
object Rejects:

  import TestResources.closeIfCloseable

  /** Runs `body`, failing the test at the caller's location unless it throws an `IllegalArgumentException`
    * whose message contains `fragment`. A value `body` returns instead is closed when it holds a resource, so
    * the unexpected success does not leak it.
    */
  def rejects(fragment: String)(body: => Any)(using loc: munit.Location): Unit =
    val outcome =
      try Right(body)
      catch case rejection: IllegalArgumentException => Left(String.valueOf(rejection.getMessage))
    outcome match
      case Right(value) =>
        Cleanup.releasingAfter(closeIfCloseable(value)):
          throw new munit.FailException(s"expected a rejection mentioning '$fragment', got $value", loc)
      case Left(message) if !message.contains(fragment) =>
        throw new munit.FailException(s"expected a rejection mentioning '$fragment', got '$message'", loc)
      case Left(_) => ()

  /** Runs `body` and returns the `T` it throws, failing the test at the caller's location when it throws
    * nothing or something else (kept as the failure's cause).
    *
    * munit's `intercept` catches only `NonFatal` throwables, so a `LinkageError`, `InterruptedException` or
    * `OutOfMemoryError` escapes it and aborts the test instead of being asserted on. Use this helper for
    * those fatal types and plain `intercept` for the rest. A value `body` returns instead is closed when it
    * holds a resource, so the unexpected success does not leak it.
    */
  def interceptAny[T <: Throwable](body: => Any)(using ct: ClassTag[T], loc: munit.Location): T =
    val expected = ct.runtimeClass.getName
    val outcome =
      try Right(body)
      catch case thrown: Throwable => Left(thrown)
    outcome match
      case Left(thrown: T) => thrown
      case Left(other) =>
        throw new munit.FailException(s"expected $expected, got ${other.getClass.getName}", other, loc)
      case Right(value) =>
        Cleanup.releasingAfter(closeIfCloseable(value)):
          throw new munit.FailException(s"expected $expected to be thrown, got $value", loc)
