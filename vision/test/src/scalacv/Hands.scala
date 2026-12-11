package scalacv

import scalacv.vision.{Hand21Finger, Keypoint, Pose, PoseTopology}

/** Synthetic Hand21 poses for the gesture suites: pure geometry, no model. */
object Hands:

  /** Where the wrist sits; every landmark the gesture rules never read sits there with it. */
  private val WristPoint = Point(50, 100)

  /** Each finger's own column, so no two fingers' joints coincide. */
  private def column(finger: Hand21Finger): Double = finger match
    case Hand21Finger.Thumb => 30
    case Hand21Finger.Index => 42
    case Hand21Finger.Middle => 50
    case Hand21Finger.Ring => 58
    case Hand21Finger.Pinky => 66

  /** A Hand21 pose with exactly the `extended` fingers out; every keypoint carries `tipScore`.
    *
    * Each finger sets the two landmarks `GestureRecognizer` compares, its PIP joint and its tip. An extended
    * finger's tip sits far from the wrist (up the frame), a curled one's close to it.
    */
  def pose(extended: Set[Hand21Finger], tipScore: Float = 0.9f): Pose =
    val fingers: Map[Int, Point] =
      Hand21Finger.values.toSeq
        .flatMap: finger =>
          val x = column(finger)
          val out = extended(finger)
          Seq(
            PoseTopology.hand21Pip(finger) -> Point(x, if out then 60 else 55),
            PoseTopology.hand21Tip(finger) -> Point(x, if out then 20 else 82)
          )
        .toMap
    val placed = fingers + (PoseTopology.Hand21Wrist -> WristPoint)
    val names = PoseTopology.Hand21.names
    val keypoints = names.indices.map: index =>
      Keypoint(names(index), placed.getOrElse(index, WristPoint), tipScore)
    Pose(keypoints, PoseTopology.Hand21)
