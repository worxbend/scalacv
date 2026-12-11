package scalacv

import org.opencv.core.Mat

import scalacv.vision.*

/** Detects faces with a Haar cascade — the heritage detector.
  *
  * The cascade is resolved from the bytedeco payload at runtime (no vendored XML). `Cascades.load` returns it
  * already in a [[Managed]] that frees it through the `delete(long)` bridge with the finalizer disarmed;
  * callers who build their own `CascadeClassifier` get the same release with `import Cascades.given`.
  */
object FaceDetectHaar:

  /** Returns the detected face rectangles, or a Left if the cascade is unavailable (Windows) or the native
    * detection fails (an image the cascade cannot convert to grey).
    */
  def run(image: Mat): Either[CvError, Seq[Rect]] =
    Cascades
      .load(CascadeName.FrontalFaceAlt)
      .flatMap: managed =>
        Cv.attempt("CascadeClassifier.detectMultiScale"):
          managed.use(c => image.detect(c, scaleFactor = 1.05, minNeighbors = 1))

@main def haar(): Unit =
  OpenCv.load()
  // The synthetic face lives in the test; here we just show the wiring on a face-free synthetic shapes scene
  // (Fixtures.shapes).
  Fixtures.shapes().use { m =>
    FaceDetectHaar.run(m) match
      case Right(faces) => println(s"found ${faces.size} face(s)")
      case Left(err) => println(s"cascade unavailable: ${err.getMessage}")
  }
