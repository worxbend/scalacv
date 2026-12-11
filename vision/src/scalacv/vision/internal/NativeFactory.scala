package scalacv.vision.internal

import scalacv.{Cv, CvError}

/** The one way this module calls an OpenCV factory that hands back a native object.
  *
  * A factory throws when this OpenCV build lacks the algorithm, which `Cv.attempt` turns into a `Left`. The
  * null check is defensive: wrapping a null in `Managed` would surface later as an opaque "already released"
  * at the first use, so a null result travels in the `Either` as the same [[CvError.NativeCall]].
  */
private[vision] object NativeFactory:

  /** Runs `make` under `operation`; a native failure or a null result is a `Left` (`missing` names the absent
    * object).
    */
  def create[A <: AnyRef](operation: String, missing: => String)(make: => A): Either[CvError, A] =
    Cv.attempt(operation)(make)
      .flatMap: native =>
        if native == null then Left(CvError.NativeCall(operation, IllegalStateException(missing)))
        else Right(native)
