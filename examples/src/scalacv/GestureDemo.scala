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

  val keypointConfidence = 0.9f
  val wrist = Point(50, 100)

  def hand(extended: Set[Hand21Finger]): Pose =
    val fingerPoints: Map[Int, Point] = Hand21Finger.values.toSeq.flatMap { finger =>
      val isExtended = extended(finger)
      val x = fingerX(finger)
      Seq(
        PoseTopology.hand21Pip(finger) -> Point(x, if isExtended then extendedPipY else curledPipY),
        PoseTopology.hand21Tip(finger) -> Point(x, if isExtended then extendedTipY else curledTipY)
      )
    }.toMap
    val keypoints = PoseTopology.Hand21.names.zipWithIndex.map: (name, index) =>
      Keypoint(name, fingerPoints.getOrElse(index, wrist), keypointConfidence)
    Pose(keypoints, PoseTopology.Hand21)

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
