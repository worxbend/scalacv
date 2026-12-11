package scalacv

import org.opencv.core.Mat

import scalacv.vision.*

/** Generates an ArUco marker and detects it back — a round trip. */
object ArucoMarkers:

  def run(image: Mat): Seq[Int] = Aruco.detect(image).map(_.id)

  def roundTrip(id: Int): Seq[Int] =
    OpenCv.load()
    Fixtures.arucoMarker(id).use(run)

@main def aruco(id: Int): Unit =
  val ids = ArucoMarkers.roundTrip(id)
  if ids.nonEmpty then println(s"detected marker id(s): ${ids.mkString(", ")}")
  else println("no markers detected")
