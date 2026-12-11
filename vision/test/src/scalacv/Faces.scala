package scalacv

import scalacv.vision.{Face, FaceDetect}

/** Face fixtures for the pure-geometry suites. */
object Faces:

  /** A detection at `box` whose landmarks and score do not matter to the assertion. */
  def at(box: Rect): Face = Face(box, Seq.fill(FaceDetect.LandmarkCount)(Point(0, 0)), 0.9f)
