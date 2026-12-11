package scalacv

/** Asserts a precondition rejection by what it says, not only by its type.
  *
  * A bare `intercept[IllegalArgumentException]` passes on any argument check anywhere along the call, even
  * one that fires for the wrong reason. `rejects` also pins a fragment of the message, so the test proves
  * which operation, parameter or value was refused.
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
