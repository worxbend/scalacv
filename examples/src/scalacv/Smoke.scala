package scalacv

import java.awt.GraphicsEnvironment

import org.opencv.core.{Core, CvType, Mat}
import org.opencv.dnn.Net
import org.opencv.objdetect.{ArucoDetector, CascadeClassifier, QRCodeDetector}

import scalacv.vision.Cascades.given
import scalacv.vision.Dnn.given

/** Proves the natives load and work on this platform.
  *
  * Deliberately allocates a real Mat instead of printing `Core.VERSION`. `Core.VERSION` is a plain static
  * String resolved from constants at class-init: a program with zero natives on the classpath prints the
  * OpenCV version and exits 0, so a gate built on it passes on any machine, on any platform, having proved
  * nothing. Allocating a Mat crosses JNI, which is the thing under test.
  *
  * Every native object it touches is released. Even so, the process can exit non-zero *after* a fully
  * successful run: OpenCV/OpenBLAS native teardown at JVM shutdown occasionally crashes, and that is outside
  * this program's control. So the gate's success signal is the `OK` line on stdout, not the exit code — CI
  * asserts on that line. (`Runtime.halt(0)` would force a clean code, but it bypasses Mill's runMain
  * completion handshake, which makes Mill report the run as failed instead. The teardown crash is cosmetic
  * for a library anyway: the user's application owns its own shutdown.)
  */
@main def smoke(): Unit =
  OpenCv.load()

  given Releasable[ArucoDetector] = Releasable.nativeHandle
  given Releasable[QRCodeDetector] = Releasable.nativeHandle

  Managed.use(Mat(8, 8, CvType.CV_8UC3)): m =>
    require(m.rows == 8 && m.cols == 8, s"expected an 8x8 Mat, got ${m.rows}x${m.cols}")
    require(!m.empty, "the Mat should not be empty")

    // Construct one of each detector to prove its module linked, then release it immediately.
    def reachable[A <: AnyRef](make: => A)(using Releasable[A]): Boolean =
      Managed.use(make)(_ ne null)

    println(s"headless      = ${GraphicsEnvironment.isHeadless}")
    println(s"DISPLAY       = ${Option(System.getenv("DISPLAY")).getOrElse("<unset>")}")
    println(s"Core.VERSION  = ${Core.VERSION}  (a constant — proves nothing on its own)")
    println(s"Mat           = ${m.rows}x${m.cols} type=${m.`type`}  (allocated across JNI)")
    println(s"objdetect     = ${reachable(CascadeClassifier())}")
    println(s"aruco         = ${reachable(ArucoDetector())}")
    println(s"qrcode        = ${reachable(QRCodeDetector())}")
    println(s"dnn           = ${reachable(Net())}")
    println("OK")
