package scalacv

import scalacv.vision.*
import scalacv.vision.Hand21Finger.{Index, Middle, Thumb}

/** Static hand-gesture recognition from synthetic Hand21 poses — no model, pure geometry. */
class GestureTest extends munit.FunSuite:

  test("a closed hand is a fist"):
    assertEquals(GestureRecognizer.recognize(Hands.pose(Set.empty)), HandGesture.Fist)

  test("all fingers out is an open palm"):
    assertEquals(GestureRecognizer.recognize(Hands.pose(Hand21Finger.values.toSet)), HandGesture.OpenPalm)

  test("thumb only is thumbs up"):
    assertEquals(GestureRecognizer.recognize(Hands.pose(Set(Thumb))), HandGesture.ThumbsUp)

  test("index only is pointing"):
    assertEquals(GestureRecognizer.recognize(Hands.pose(Set(Index))), HandGesture.Pointing)

  test("index and middle is victory"):
    assertEquals(GestureRecognizer.recognize(Hands.pose(Set(Index, Middle))), HandGesture.Victory)

  test("a non-Hand21 pose is rejected"):
    val body = Pose(Seq(Keypoint("nose", Point(0, 0), 0.9f)), PoseTopology(Seq("nose"), Seq.empty))
    intercept[IllegalArgumentException](GestureRecognizer.recognize(body))

  test("a finger whose middle joint is unscored is not extended, however confident the tip"):
    // Geometrically the index is out (tip far above the wrist, joint near it), and the tip's score
    // clears the gate — but the middle joint the comparison runs against was never really seen. Gating
    // only the tip would call this finger extended (Pointing); it must read as not extended (Fist).
    val base = Hands.pose(Set(Index))
    val indexPip = PoseTopology.hand21Pip(Index)
    val unscoredJoint = base.keypoints.updated(indexPip, base.keypoints(indexPip).copy(score = 0.1f))
    val pose = Pose(unscoredJoint, base.topology)
    assertEquals(GestureRecognizer.recognize(pose, minScore = 0.3f), HandGesture.Fist)

  test("a NaN-scored or non-finite wrist yields Unknown"):
    val base = Hands.pose(Set(Index))
    val wrist = base.keypoints(PoseTopology.Hand21Wrist)
    for badWrist <- Seq(
        wrist.copy(score = Float.NaN),
        wrist.copy(point = Point(Double.NaN, 100)),
        wrist.copy(point = Point(Double.PositiveInfinity, 100))
      )
    do
      val pose = Pose(base.keypoints.updated(PoseTopology.Hand21Wrist, badWrist), base.topology)
      assertEquals(GestureRecognizer.recognize(pose, minScore = 0.3f), HandGesture.Unknown)

  test("non-finite finger tip or joint coordinates are never classified as extended"):
    val curled = Hands.pose(Set.empty)
    val extended = Hands.pose(Set(Index))
    val indexTip = PoseTopology.hand21Tip(Index)
    val indexPip = PoseTopology.hand21Pip(Index)
    val nonFinitePoints = Seq(
      Point(Double.PositiveInfinity, 20),
      Point(42, Double.PositiveInfinity),
      Point(Double.NegativeInfinity, 20),
      Point(42, Double.NegativeInfinity),
      Point(Double.NaN, 20)
    )
    for badPoint <- nonFinitePoints do
      for
        base <- Seq(curled, extended)
        index <- Seq(indexTip, indexPip)
      do
        val updated = base.keypoints.updated(index, base.keypoints(index).copy(point = badPoint))
        val pose = Pose(updated, base.topology)
        assertEquals(GestureRecognizer.recognize(pose), HandGesture.Fist)

  test("NaN minScore is rejected"):
    val pose = Hands.pose(Set.empty)
    intercept[IllegalArgumentException](GestureRecognizer.recognize(pose, minScore = Float.NaN))
