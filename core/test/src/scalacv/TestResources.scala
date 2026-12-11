package scalacv

/** Frees what a test got back when it expected a failure, so the failed assertion does not also leak it. */
object TestResources:

  /** Closes `value` when it is `AutoCloseable`, or when it is a `Right` or `Some` wrapping one, however
    * deeply nested; anything else is left alone.
    */
  def closeIfCloseable(value: Any): Unit = value match
    case closeable: AutoCloseable => closeable.close()
    case Right(inner) => closeIfCloseable(inner)
    case Some(inner) => closeIfCloseable(inner)
    case _ => ()
