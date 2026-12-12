package scalacv.vision

import java.util.Locale

import scalacv.*

/* The pose data model: keypoints, topologies and the immutable [[Pose]] they make up, plus the skeleton
 * drawing overlay. The tensor decode that produces a Pose from a network lives in PoseEstimator.scala, and
 * head orientation via solvePnP in HeadPose.scala.
 */

/** One named landmark of a [[Pose]] — a point in image pixels and the model's confidence in it. */
final case class Keypoint(name: String, point: Point, score: Float)

/** A keypoint naming and connectivity scheme — the "which landmark is which, and which bones connect them"
  * that a pose model implies but does not carry.
  *
  * @param names
  *   the keypoint names, in the model's output order.
  * @param edges
  *   index pairs that form the skeleton's bones (for drawing).
  * @throws IllegalArgumentException
  *   if an edge references an index outside `names`.
  */
final case class PoseTopology(names: Seq[String], edges: Seq[(Int, Int)]):
  require(
    edges.forall(isValidEdge),
    s"every edge must reference valid keypoint indices in [0, ${names.size}), got " +
      edges.filterNot(isValidEdge).mkString(", ")
  )

  private def isValidEdge(edge: (Int, Int)): Boolean = edge match
    case (a, b) => names.indices.contains(a) && names.indices.contains(b)

  /** The number of keypoints this topology expects. */
  def size: Int = names.size

object PoseTopology:

  /** Builds and validates a `PoseTopology`, copying `names` and `edges` so later edits to the caller's
    * storage cannot bypass the construction-time edge checks. `Vector.toVector` is the identity, so the
    * common path allocates nothing.
    */
  def apply(names: Seq[String], edges: Seq[(Int, Int)]): PoseTopology =
    new PoseTopology(names.toVector, edges.toVector)

  /** The 17-keypoint COCO body layout used by MoveNet and OpenPose(COCO). */
  val CocoBody17: PoseTopology = PoseTopology(
    names = Seq(
      "nose",
      "left_eye",
      "right_eye",
      "left_ear",
      "right_ear",
      "left_shoulder",
      "right_shoulder",
      "left_elbow",
      "right_elbow",
      "left_wrist",
      "right_wrist",
      "left_hip",
      "right_hip",
      "left_knee",
      "right_knee",
      "left_ankle",
      "right_ankle"
    ),
    edges = Seq(
      (0, 1),
      (0, 2),
      (1, 3),
      (2, 4), // head
      (5, 6), // shoulders
      (5, 7),
      (7, 9), // left arm
      (6, 8),
      (8, 10), // right arm
      (5, 11),
      (6, 12),
      (11, 12), // torso
      (11, 13),
      (13, 15), // left leg
      (12, 14),
      (14, 16) // right leg
    )
  )

  /** [[Hand21]]'s wrist landmark index: the first keypoint of a hand pose, the root every finger hangs from.
    */
  val Hand21Wrist: Int = 0

  /** The tip landmark index of `finger` in [[Hand21]], e.g. `8` for [[Hand21Finger.Index]]. Index a hand
    * [[Pose]]'s keypoints with it instead of hard-coding MediaPipe's numbering.
    */
  def hand21Tip(finger: Hand21Finger): Int = hand21FingerBase(finger) + 3

  /** The joint two landmarks below the tip of `finger` in [[Hand21]]: the thumb's MCP, or a finger's PIP,
    * e.g. `6` for [[Hand21Finger.Index]]. A finger whose tip lies farther from the wrist than this joint is
    * extended — the test [[GestureRecognizer]] uses. Its landmark is named `<finger>_mcp` in [[Hand21]]'s
    * uniform naming, whatever the anatomical joint.
    */
  def hand21Pip(finger: Hand21Finger): Int = hand21FingerBase(finger) + 1

  /** Each finger's four landmarks follow the wrist, base joint first. */
  private def hand21FingerBase(finger: Hand21Finger): Int = 1 + finger.ordinal * 4

  /** The 21-landmark hand layout used by MediaPipe Hands: wrist, then thumb→pinky, four points each.
    *
    * The indices follow MediaPipe, but the names use `<finger>_cmc`, `_mcp`, `_ip` and `_tip` for every
    * finger, not MediaPipe's per-finger anatomical names. Look joints up by index ([[hand21Tip]],
    * [[hand21Pip]]), not by name.
    */
  val Hand21: PoseTopology =
    val fingers = Hand21Finger.values.toSeq
    // Thumb naming; the other fingers read mcp/pip/dip/tip, but the count is what matters for the skeleton,
    // so a uniform four-per-finger naming keeps it simple.
    val joints = Seq("cmc", "mcp", "ip", "tip")
    val names = "wrist" +: fingers.flatMap(f => joints.map(j => s"${f.landmarkName}_$j"))
    val edges = fingers.flatMap: finger =>
      val base = hand21FingerBase(finger)
      Seq((Hand21Wrist, base)) ++ (0 until 3).map(k => (base + k, base + k + 1))
    PoseTopology(names, edges)

/** A detected pose — an ordered set of [[Keypoint]]s for a known [[PoseTopology]], as plain immutable data
  * that stays valid after the frame and the network output are freed.
  *
  * @throws IllegalArgumentException
  *   if `keypoints.size != topology.size`.
  */
final case class Pose(keypoints: Seq[Keypoint], topology: PoseTopology):
  // The topology is an index scheme over these keypoints, so the two lengths are one fact, not two.
  // Without this check the mismatch is not caught anywhere — it surfaces later as an
  // IndexOutOfBoundsException from `bones` (whose edge indices are validated against the *topology*) or
  // from `GestureRecognizer.recognize` (which validates the *topology* is Hand21 and then reads 21
  // keypoints). Both would blame the wrong line. `Pose` is public data and the documentation encourages
  // building one by hand from your own model's output, so this is the constructor a mismatch arrives at.
  require(
    keypoints.size == topology.size,
    s"a pose must have one keypoint per topology entry: got ${keypoints.size} keypoints for a " +
      s"${topology.size}-landmark topology"
  )

  /** The keypoint with this name, if the model reported it. */
  def apply(name: String): Option[Keypoint] = keypoints.find(_.name == name)

  /** Keypoints at or above `minScore`. */
  def confident(minScore: Float = DefaultPoseMinScore): Seq[Keypoint] =
    require(!minScore.isNaN, "minScore cannot be NaN")
    keypoints.filter(_.score >= minScore)

  /** Mean confidence across all keypoints — a quick "is there a pose here at all" score. */
  def meanScore: Float = if keypoints.isEmpty then 0f else keypoints.map(_.score).sum / keypoints.size

  /** The skeleton's bones as point pairs, keeping only those whose **both** endpoints clear `minScore`. Ready
    * to draw.
    */
  def bones(minScore: Float = DefaultPoseMinScore): Seq[(Point, Point)] =
    require(!minScore.isNaN, "minScore cannot be NaN")
    // Keep `collect` over `this.keypoints` on the IndexedSeq path so Pose$$anon$1 retains its
    // (Float, Pose) JVM constructor for v0.4.x binary compatibility.
    keypoints match
      case _: IndexedSeq[?] =>
        topology.edges.collect:
          case (a, b) if keypoints(a).score >= minScore && keypoints(b).score >= minScore =>
            (keypoints(a).point, keypoints(b).point)
      case _ =>
        val indexed = keypoints.toIndexedSeq
        topology.edges.flatMap: (a, b) =>
          val ka = indexed(a)
          val kb = indexed(b)
          Option.when(ka.score >= minScore && kb.score >= minScore)((ka.point, kb.point))

/** The five fingers of a [[PoseTopology.Hand21]] hand, in landmark order (thumb first). Pass one to
  * [[PoseTopology.hand21Tip]] or [[PoseTopology.hand21Pip]] for its landmark indices.
  */
enum Hand21Finger:
  case Thumb, Index, Middle, Ring, Pinky

  /** The lowercase prefix of this finger's landmark names, e.g. `thumb` in `thumb_tip`. */
  def landmarkName: String = toString.toLowerCase(Locale.ROOT)

/** The keypoint confidence the pose helpers treat as "seen" unless told otherwise. A top-level value, not a
  * member of an explicit `Pose` companion, so the case class keeps its synthetic companion.
  */
private[vision] val DefaultPoseMinScore: Float = 0.3f

/** The pose overlay on [[Image]] — an extension method so it lives beside the pose data model rather than in
  * the image class. `import scalacv.vision.*` gives `image.drawSkeleton(pose)`.
  */
extension (img: Image)

  /** Draws a [[Pose]] skeleton: a line per bone and a dot per confident keypoint. Consumes this image and
    * returns the annotated one; a failure while drawing releases it.
    */
  def drawSkeleton(
      pose: Pose,
      minScore: Float = DefaultPoseMinScore,
      color: Scalar = Scalar.Green,
      jointColor: Scalar = Scalar.Red
  ): Image =
    val bones = pose.bones(minScore)
    val joints = pose.confident(minScore)
    img.paint: m =>
      bones.foreach((a, b) => m.drawLine(a, b, color, internal.Overlay.Stroke))
      joints.foreach(kp => m.drawCircle(kp.point, internal.Overlay.JointRadius, jointColor, Thickness.Filled))
