package scalacv

/** Everything scalacv can fail with.
  *
  * Modelled as an exception hierarchy rather than a pure ADT because it has to interoperate with a JNI
  * boundary that throws: `org.opencv.core.CvException` escapes from ordinary `Imgproc` calls, and no wrapper
  * can make the core total. The API returns `Either[CvError, A]` where failure is *data-dependent* and
  * expected — a missing file, an undecodable image — and throws for programmer errors.
  */
sealed abstract class CvError(message: String, cause: Throwable | Null)
    extends RuntimeException(message, cause)

object CvError:

  /** The native libraries could not be loaded. Carries the exact dependency lines to add. When a reflective
    * access failed, `cause` preserves the underlying exception — its message names the module/package that
    * actually could not be opened.
    */
  final case class NativesMissing(details: String, cause: Throwable | Null = null)
      extends CvError(details, cause)

  /** An image could not be read or decoded: the path is unusable on this filesystem, missing, a directory, an
    * empty or unreadable file, or the bytes do not decode. `details` says which (see [[Images.read]]).
    */
  final case class DecodeFailed(path: String, details: String)
      extends CvError(s"could not decode an image from '$path': $details", null)

  /** A named resource could not be resolved, loaded, or verified — a model file, a Haar cascade, an ONNX
    * network, a downloaded artifact, a video source. Distinct from [[DecodeFailed]], which is specifically
    * about image *bytes*: an HTTP 404 for a model download, a missing `.onnx`, or a checksum mismatch is not
    * an image-decode failure and should not read like one.
    */
  final case class LoadFailed(resource: String, details: String)
      extends CvError(s"could not load '$resource': $details", null)

  /** An image could not be written. */
  final case class EncodeFailed(path: String, details: String)
      extends CvError(s"could not write an image to '$path': $details", null)

  /** A video source yielded no frame where one was expected — a file's last frame read, a camera that went
    * away, a device that never delivered. Distinct from [[LoadFailed]], which is about *opening or resolving*
    * a resource: the source here opened fine and has simply run dry, which for a finite file is the ordinary,
    * expected end rather than a failure at all.
    */
  final case class EndOfStream(source: String, details: String)
      extends CvError(s"no frame available from '$source': $details", null)

  /** A camera calibration could not be produced. Either too few views showed the whole calibration target for
    * the solver to be well-posed, or `calibrateCamera` did not converge. This is *data-dependent* — it turns
    * on how many boards the capture actually saw, not on a programmer error — so it is returned rather than
    * thrown. See `scalacv.vision.Calibration.fromChessboard`.
    */
  final case class CalibrationFailed(details: String)
      extends CvError(s"camera calibration failed: $details", null)

  /** A native call failed. Wraps `org.opencv.core.CvException`, whose message is the only information OpenCV
    * gives us — deliberately not parsed for error codes. A cause with no message is rendered by its class
    * name rather than as "null".
    *
    * Also raised, with an `IllegalStateException` cause, when a model's output shape does not match the
    * decoder (`FaceDetect`, `FaceRecognizer`, `PoseEstimator`) or an OpenCV factory returns `null` because
    * this build lacks the algorithm (`Tracker.create`, `StereoDepth`). Callers can tell those apart from a
    * native failure by the cause's type. Adding cases to the sealed `CvError` is source-incompatible for
    * exhaustive matches, so new cases are reserved for a major release.
    */
  final case class NativeCall(operation: String, cause: Throwable)
      extends CvError(
        // The rule of [[Causes.describe]], spelled out inline rather than called: Scala 3 hoists a
        // super-constructor argument that contains a lambda into a public `$superArg$` method on the
        // companion, which would be a new line in the API golden for a message-only change.
        s"OpenCV failed during $operation: " +
          (if cause.getMessage == null || cause.getMessage.isEmpty then cause.toString else cause.getMessage),
        cause
      )

  extension [A](result: Either[CvError, A])
    /** The `Right` value, or the `Left` error rethrown as-is — for call sites where a failure really is a
      * bug, or where an enclosing [[Cv.attempt]] turns the throw back into a `Left`. Found without an import:
      * it lives in the implicit scope of `Either[CvError, A]` through this companion.
      *
      * @throws CvError
      *   the `Left` value itself, the same instance.
      */
    def getOrThrow: A = result.fold(e => throw e, identity)
