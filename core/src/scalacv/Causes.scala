package scalacv

/** How a caught cause is quoted in an error detail, in one place. */
private[scalacv] object Causes:

  /** `cause`'s message, or its `toString` (which names the class) when the message is `null` or empty.
    *
    * Several exceptions that reach an error detail carry no message — a bare `ConnectException`, some
    * `java.nio.file` failures — and "could not be downloaded: null" names neither the cause nor its class.
    */
  def describe(cause: Throwable): String =
    Option(cause.getMessage).filter(_.nonEmpty).getOrElse(cause.toString)

  /** Returns `error` with `cause` attached as a suppressed exception.
    *
    * Suppressed rather than chained: a [[CvError]] is built with its cause slot already initialised, so
    * `initCause` would throw, yet the original stack trace must still reach whoever logs the error.
    */
  def attaching[E <: Throwable](error: E, cause: Throwable): E =
    if error ne cause then error.addSuppressed(cause)
    error
