package scalacv.vision

import scalacv.Cleanup

/** Guards an owned result that escapes nested scratch scopes. `body` passes the result through `keep` as it
  * builds it; when a scratch release throws after that, the kept result is closed before the failure
  * propagates, so the caller is never left with a failure and a stranded native object.
  */
private[vision] object Producing:

  def apply[A <: AutoCloseable](body: (A => A) => A): A =
    var produced: Option[A] = None
    try
      body: result =>
        produced = Some(result)
        result
    catch
      case error: Throwable =>
        produced match
          case Some(result) => Cleanup.rethrowAfterRelease(error)(result.close())
          case None => throw error
