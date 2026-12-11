package scalacv.vision.internal

/** How a caught cause is quoted in the detail of a [[scalacv.CvError]] case that has no `cause` field. */
private[vision] object Causes:

  /** `cause`'s message, or its class name when it has none, so a detail never reads "null". */
  def describe(cause: Throwable): String = Option(cause.getMessage).getOrElse(cause.getClass.getName)
