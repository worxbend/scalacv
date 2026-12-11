package scalacv

import scalacv.vision.*

/** Static hand-gesture recognition, headless. The hand landmarks here are synthetic; normally they come from
  * a hand-landmark ONNX model decoded to a `PoseTopology.Hand21` pose (see PoseEstimator).
  */
@main def gestureDemo(): Unit =
  OpenCv.load()

  enum Finger(val tip: Int, val x: Double):
    case Thumb extends Finger(4, 30)
    case Index extends Finger(8, 42)
    case Middle extends Finger(12, 50)
    case Ring extends Finger(16, 58)
    case Pinky extends Finger(20, 66)

  // The joint two landmarks below the tip in the Hand21 topology: the thumb's MCP, or a finger's PIP.
  val pipOffset = 2
  val extendedPipY = 60.0
  val extendedTipY = 20.0
  val curledPipY = 55.0
  val curledTipY = 82.0

  def hand(extended: Set[Finger]): Pose =
    val names = PoseTopology.Hand21.names
    val wrist = Point(50, 100)
    val pts = Array.fill(names.size)(wrist)
    for finger <- Finger.values do
      val isExtended = extended(finger)
      pts(finger.tip - pipOffset) = Point(finger.x, if isExtended then extendedPipY else curledPipY)
      pts(finger.tip) = Point(finger.x, if isExtended then extendedTipY else curledTipY)
    val keypoints = names.lazyZip(pts).map((name, point) => Keypoint(name, point, 0.9f))
    Pose(keypoints.toSeq, PoseTopology.Hand21)

  import Finger.*
  val samples = Seq(
    "fist" -> hand(Set.empty),
    "point" -> hand(Set(Index)),
    "victory" -> hand(Set(Index, Middle)),
    "thumbs up" -> hand(Set(Thumb)),
    "open palm" -> hand(Finger.values.toSet)
  )
  for (label, pose) <- samples do println(f"$label%-10s -> ${GestureRecognizer.recognize(pose)}")
  println("OK")
