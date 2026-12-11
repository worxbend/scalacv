package scalacv

import scalacv.vision.*

/** Static hand-gesture recognition, headless. The hand landmarks here are synthetic; normally they come from
  * a hand-landmark ONNX model decoded to a `PoseTopology.Hand21` pose (see PoseEstimator).
  */
@main def gestureDemo(): Unit =
  OpenCv.load()

  val fingerX = Map(
    Hand21Finger.Thumb -> 30.0,
    Hand21Finger.Index -> 42.0,
    Hand21Finger.Middle -> 50.0,
    Hand21Finger.Ring -> 58.0,
    Hand21Finger.Pinky -> 66.0
  )
  val extendedPipY = 60.0
  val extendedTipY = 20.0
  val curledPipY = 55.0
  val curledTipY = 82.0

  def hand(extended: Set[Hand21Finger]): Pose =
    val names = PoseTopology.Hand21.names
    val wrist = Point(50, 100)
    val pts = Array.fill(names.size)(wrist)
    for finger <- Hand21Finger.values do
      val isExtended = extended(finger)
      val x = fingerX(finger)
      pts(PoseTopology.hand21Pip(finger)) = Point(x, if isExtended then extendedPipY else curledPipY)
      pts(PoseTopology.hand21Tip(finger)) = Point(x, if isExtended then extendedTipY else curledTipY)
    val keypoints = names.lazyZip(pts).map((name, point) => Keypoint(name, point, 0.9f))
    Pose(keypoints.toSeq, PoseTopology.Hand21)

  import Hand21Finger.*
  val samples = Seq(
    "fist" -> hand(Set.empty),
    "point" -> hand(Set(Index)),
    "victory" -> hand(Set(Index, Middle)),
    "thumbs up" -> hand(Set(Thumb)),
    "open palm" -> hand(Hand21Finger.values.toSet)
  )
  for (label, pose) <- samples do println(f"$label%-10s -> ${GestureRecognizer.recognize(pose)}")
  println("OK")
