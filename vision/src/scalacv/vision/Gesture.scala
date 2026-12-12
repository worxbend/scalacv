package scalacv.vision

import scalacv.*

/** A recognised static hand gesture. */
enum HandGesture:
  case Fist, OpenPalm, ThumbsUp, Pointing, Victory, Unknown

/** Static hand-gesture recognition from a [[PoseTopology.Hand21]] hand pose.
  *
  * This is the rule-based layer on top of hand-landmark estimation: given the 21 landmarks (from a hand model
  * run through [[Dnn]] and decoded with [[PoseEstimator]]), it decides which fingers are extended and names
  * the gesture. No model of its own — pure geometry — so it is deterministic and testable.
  *
  * It is also the entry point for **sign language**: static fingerspelling shapes are exactly this (extend
  * the ruleset, or classify the landmark vector with your own model); dynamic signs add a temporal classifier
  * over a sequence of these poses — see the docs.
  *
  * {{{
  * val gesture = GestureRecognizer.recognize(handPose) // handPose: Pose over PoseTopology.Hand21
  * }}}
  */
object GestureRecognizer:

  /** Names the gesture in `pose`, which must be a 21-landmark hand pose. `minScore` gates which keypoints are
    * trusted; a finger whose tip *or middle joint* is below it counts as not extended.
    *
    * @throws IllegalArgumentException
    *   if `pose` does not have the 21 landmarks of [[PoseTopology.Hand21]].
    */
  def recognize(pose: Pose, minScore: Float = DefaultPoseMinScore): HandGesture =
    require(
      pose.topology.size == PoseTopology.Hand21.size,
      s"gesture recognition needs a Hand21 pose (21 landmarks), got ${pose.topology.size}"
    )
    require(!minScore.isNaN, "minScore cannot be NaN")
    val kp = pose.keypoints.toIndexedSeq
    val wristKp = kp(PoseTopology.Hand21Wrist)
    if !wristKp.point.isFinite || wristKp.score.isNaN then HandGesture.Unknown
    else
      val wrist = wristKp.point

      // A finger is extended when its tip sits farther from the wrist than its middle joint — orientation
      // independent, so it holds whichever way the hand is turned. BOTH landmarks must clear `minScore` and
      // be finite: comparing against an unseen or non-finite landmark (e.g., an infinite tip coordinate whose
      // distance to the wrist is +Inf) would read a curled or corrupted finger as extended.
      def extended(tip: Int, joint: Int): Boolean =
        val tipKp = kp(tip)
        val jointKp = kp(joint)
        tipKp.score >= minScore && jointKp.score >= minScore &&
        tipKp.point.isFinite && jointKp.point.isFinite &&
        tipKp.point.distanceTo(wrist) > jointKp.point.distanceTo(wrist)

      def fingerExtended(finger: Hand21Finger): Boolean =
        extended(PoseTopology.hand21Tip(finger), PoseTopology.hand21Pip(finger))

      val thumb = fingerExtended(Hand21Finger.Thumb)
      val index = fingerExtended(Hand21Finger.Index)
      val middle = fingerExtended(Hand21Finger.Middle)
      val ring = fingerExtended(Hand21Finger.Ring)
      val pinky = fingerExtended(Hand21Finger.Pinky)

      (thumb, index, middle, ring, pinky) match
        case (false, false, false, false, false) => HandGesture.Fist
        case (true, false, false, false, false) => HandGesture.ThumbsUp
        case (false, true, false, false, false) => HandGesture.Pointing
        case (false, true, true, false, false) => HandGesture.Victory
        case (t, i, m, r, p) if Seq(t, i, m, r, p).count(identity) >= 4 => HandGesture.OpenPalm
        case _ => HandGesture.Unknown
