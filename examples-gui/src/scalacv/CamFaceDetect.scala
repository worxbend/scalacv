package scalacv

import java.io.ByteArrayInputStream

import scala.util.control.NonFatal

import javafx.animation.AnimationTimer
import javafx.application.{Application, Platform}
import javafx.scene.image.{Image, ImageView}
import javafx.scene.{Group, Scene}
import javafx.stage.Stage
import org.opencv.core.Mat
import org.opencv.objdetect.CascadeClassifier
import org.opencv.videoio.VideoCapture

import scalacv.vision.*

/** The heritage webcam face-detector, on JavaFX.
  *
  * This is the one place a GUI toolkit is allowed: `examples-gui` is never built in CI and never published,
  * because OpenJFX resolves per-host. Each frame clone lives in a `Managed.use` block, so it is freed even
  * when detection throws. The camera and the cascade are released exactly once, by whichever comes first of
  * the window's close request and `Application.stop`, and the capture is freed even if the cascade release
  * throws.
  *
  * It needs a camera and a display, so it is not part of any automated gate — it exists to show the full
  * pipeline, not to be tested here. Run with: `./mill examples-gui.runMain scalacv.CamFaceDetect`.
  */
class CamFaceDetect extends Application:
  import CamFaceDetect.Session

  // Set once both native objects are acquired and cleared by the first shutdown, which is what makes a close
  // request followed by `stop()` release each object once. Touched only on the JavaFX application thread.
  private var session: Option[Session] = None

  override def start(stage: Stage): Unit =
    OpenCv.load()

    val view = ImageView()
    stage.setScene(Scene(Group(view), 640, 480))
    stage.setTitle("scalacv — camera face detect")
    stage.show()

    val capture = VideoCapture(0)
    if !capture.isOpened then
      capture.release()
      throw IllegalStateException("no camera available on device 0")
    val cascade = Cascades.load(CascadeName.FrontalFaceAlt) match
      case Right(c) => c
      case Left(e) =>
        capture.release()
        throw IllegalStateException(s"cannot load the face cascade: ${e.getMessage}", e)

    val timer = new AnimationTimer:
      // A frame that throws would throw again on every pulse, so the first failure ends the session and the
      // application instead of spinning; the error is rethrown to the JavaFX thread's handler.
      override def handle(now: Long): Unit =
        try showNextFrame(capture, cascade, view)
        catch
          case NonFatal(e) =>
            shutdown()
            Platform.exit()
            throw e
    session = Some(Session(capture, cascade, timer))
    stage.setOnCloseRequest(_ => shutdown())
    timer.start()

  override def stop(): Unit = shutdown()

  /** Stops the frame loop and frees the native objects. Idempotent: only the first call finds a session. */
  private def shutdown(): Unit =
    session.foreach: running =>
      session = None
      running.timer.stop()
      try running.cascade.release()
      finally running.capture.release()

  /** Detects and boxes faces on the next camera frame, if one is ready, and shows it in `view`. */
  private def showNextFrame(
      capture: VideoCapture,
      cascade: Managed[CascadeClassifier],
      view: ImageView
  ): Unit =
    Video.frames(capture) { frames =>
      if frames.hasNext then
        Managed.use(frames.next().clone()) { frame =>
          val faces = frame.detect(cascade.get)
          for f <- faces do frame.drawRect(f, Scalar.Green, Thickness.Stroke(2))
          view.setImage(toFxImage(frame))
        }
    }

  /** Encodes an OpenCV Mat to a JavaFX Image through PNG bytes — no SwingFXUtils, no AWT. */
  private def toFxImage(mat: Mat): Image =
    Images.encode(mat, ".png") match
      case Right(bytes) => Image(ByteArrayInputStream(bytes))
      case Left(err) => throw IllegalStateException(s"could not encode frame: ${err.getMessage}", err)

object CamFaceDetect:
  private final case class Session(
      capture: VideoCapture,
      cascade: Managed[CascadeClassifier],
      timer: AnimationTimer
  )

  def main(args: Array[String]): Unit = Application.launch(classOf[CamFaceDetect], args*)
