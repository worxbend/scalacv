package scalacv

import org.opencv.core.CvException

/** The error policy.
  *
  * The core cannot be "total". `org.opencv.core.CvException` escapes from ordinary in-memory operations,
  * including on the empty Mat that a failed `imread` hands back, and no wrapper can prevent that. So scalacv
  * draws the line deliberately:
  *
  *   - **`Either[CvError, A]`** where failure is data-dependent and expected — a file that is not there,
  *     bytes that do not decode, a model that will not load.
  *   - **Thrown `IllegalArgumentException`** for precondition violations, which are programmer errors and
  *     should not be pattern-matched.
  *   - **Propagated [[CvError.NativeCall]]** for everything OpenCV throws at us that we did not anticipate.
  *     Wrapped so the operation is named, never swallowed.
  */
object Cv:

  /** Runs a native call, naming it if OpenCV throws.
    *
    * The message is preserved verbatim and deliberately not parsed. OpenCV's error text is not a stable
    * interface, and turning it into error codes would be inventing structure that upstream does not promise.
    *
    * @return
    *   `Right` with the value on success; `Left(e)` unchanged when the body throws a [[CvError]] `e`;
    *   `Left(CvError.NativeCall(operation, e))` when it throws a `CvException` or a bare
    *   `java.lang.Exception` (what OpenCV's JNI layer throws). Every other throwable — including
    *   `IllegalArgumentException` and other `Exception` subclasses — propagates.
    */
  def attempt[A](operation: String)(a: => A): Either[CvError, A] =
    try Right(a)
    catch
      case e: CvError => Left(e)
      case e: Exception if isNativeFailure(e) => Left(CvError.NativeCall(operation, e))

  /** Whether `e` is something OpenCV threw: a `CvException`, or the bare `java.lang.Exception` that
    * `throwJavaException` falls back to for failures that are not `cv::Exception` (`std::bad_alloc`,
    * `std::out_of_range`, unknown). The exact class is matched so genuine programmer errors —
    * `IllegalArgumentException`, `RuntimeException` and other subclasses — still propagate.
    */
  private[scalacv] def isNativeFailure(e: Throwable): Boolean =
    e.isInstanceOf[CvException] || e.getClass == classOf[Exception]

  /** As [[attempt]], but rethrows. For call sites where a failure really is a bug.
    *
    * @throws CvError
    *   a [[CvError]] thrown by the body, as-is, or [[CvError.NativeCall]] wrapping a native failure. Every
    *   other throwable propagates unchanged, as in [[attempt]].
    */
  def orThrow[A](operation: String)(a: => A): A =
    attempt(operation)(a).getOrThrow
