import scalacv.*
import scalacv.vision.*
import scalacv.graphs.*
import scalacv.zio.*
import org.opencv.core.{CvType, Mat}
import scala.util.Using
import _root_.zio.{Runtime, Unsafe, ZIO}

/** Compiled with Scala 3.3.8 and executed on JDK 17 against packaged jars only. */
object ScalaConsumerSmoke:
  def main(args: Array[String]): Unit =
    val spec = System.getProperty("java.specification.version")
    assert(spec == "17", s"expected JDK 17, got $spec")
    OpenCv.load()
    Using.resource(Picture.circle(Point(16, 16), 8).fillColor(Color.Red).render(32, 32)) { image =>
      assert(image.width == 32, s"expected a 32 px wide render, got ${image.width}")
      val codes = image.qrCodes // vision extension and JNI, not just a class literal
      assert(codes.isEmpty, s"expected no QR codes on a plain circle, got $codes")
      Using.resource(image.copy.gray) { gray =>
        assert(gray.channels == 1, s"expected a 1-channel gray image, got ${gray.channels}")
      }
    }

    val effect = ZIO.scoped {
      for
        mat <- new Mat(8, 8, CvType.CV_8UC1).scoped
        rows <- ZIO.attemptBlocking(mat.rows())
      yield rows
    }
    val rows = Unsafe.unsafe { implicit unsafe =>
      Runtime.default.unsafe.run(effect).getOrThrowFiberFailure()
    }
    assert(rows == 8, s"expected an 8-row scoped Mat, got $rows")
    // run.sh pins its natives coordinates and floor compiler to these lines (see ConsumerSmoke.java).
    println(s"OPENCV-ARTIFACT=${Build.openCvArtifactVersion}")
    println(s"OPENBLAS-ARTIFACT=${Build.openBlasArtifactVersion}")
    println(s"SCALA-VERSION=${Build.scalaVersion}")
    println("SCALA-CONSUMER-OK")
