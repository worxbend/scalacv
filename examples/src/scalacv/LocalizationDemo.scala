package scalacv

import scala.util.Using

import scalacv.vision.*

/** Localization and reactive navigation, headless: recover a camera pose from known landmarks (solvePnP), and
  * pick a steering direction from a synthetic depth map.
  */
@main def localizationDemo(): Unit =
  OpenCv.load()

  val focal = 600.0
  val (cx, cy) = (320.0, 240.0)
  val landmarks = Seq(
    Point3(-1.0, -1.0, 6.0),
    Point3(1.0, -1.0, 6.5),
    Point3(-1.0, 1.0, 7.0),
    Point3(1.0, 1.0, 5.5),
    Point3(0.0, 0.0, 8.0),
    Point3(0.6, -0.4, 7.2)
  )
  // Project them as seen from a camera at world (2,0,0), then localize from the correspondences.
  val seen = landmarks.map(p => Point(focal * (p.x - 2.0) / p.z + cx, focal * p.y / p.z + cy))
  Localizer.locate(landmarks, seen, Intrinsics(focal, focal, cx, cy)) match
    case Some(pose) =>
      val at = pose.location
      println(f"localized at world position (${at.x}%.2f, ${at.y}%.2f, ${at.z}%.2f)")
    case None => println("could not localize")

  // Steer from a depth map with a near obstacle on the right.
  val disparity = Image
    .blank(300, 150, Scalar.Black, channels = 1)
    .drawRect(Rect(120, 0, 180, 150), Scalar(220), Thickness.Filled)
  Using.resource(disparity): depth =>
    val guidance = Navigator.steer(depth)
    println(f"steering: ${guidance.steering} (clearance ahead ${guidance.clearanceAhead}%.2f)")
  println("OK")
