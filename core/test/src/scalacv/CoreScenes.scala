package scalacv

import org.opencv.core.{CvType, Mat, Point as CvPoint, Scalar as CvScalar}
import org.opencv.imgproc.Imgproc

/** Drawn scenes the core suites share. No image assets ship, so every fixture is drawn; each returns a fresh,
  * caller-owned Mat, released here only if drawing fails.
  */
object CoreScenes:

  /** A 160×120 BGR scene with a grey background (30), a filled rectangle at `rectGrey` and a white circle:
    * three well-separated levels, so a threshold, an edge detector or a histogram has something to find.
    */
  def bimodal(rectGrey: Double): Mat =
    val m = Mat(120, 160, CvType.CV_8UC3, CvScalar(30, 30, 30))
    Cleanup.releasingOnFailure(m.release()):
      Imgproc.rectangle(m, CvPoint(20, 20), CvPoint(70, 90), CvScalar(rectGrey, rectGrey, rectGrey), -1)
      Imgproc.circle(m, CvPoint(115, 60), 30, CvScalar(255, 255, 255), -1)
      m

  /** The width of every [[identifiableFrame]]. */
  val IdentifiableWidth = 96

  /** The height of every [[identifiableFrame]]. */
  val IdentifiableHeight = 64

  /** The left edge of [[identifiableFrame]] `i`'s white square. */
  def identifiableSquareX(i: Int): Int = 4 + i * 8

  /** The uniform background grey of [[identifiableFrame]] `i`. */
  def identifiableGrey(i: Int, greyStep: Int): Double = (20 + i * greyStep).toDouble

  /** Frame `i` of a 96×64 BGR clip that makes a dropped, repeated or reordered frame visible: a uniform grey
    * of [[identifiableGrey]] and an 8×8 white square whose left edge sits at [[identifiableSquareX]].
    */
  def identifiableFrame(i: Int, greyStep: Int): Mat =
    val grey = identifiableGrey(i, greyStep)
    val squareX = identifiableSquareX(i)
    val m = Mat(IdentifiableHeight, IdentifiableWidth, CvType.CV_8UC3, CvScalar(grey, grey, grey))
    Cleanup.releasingOnFailure(m.release()):
      Imgproc.rectangle(m, CvPoint(squareX, 4), CvPoint(squareX + 8, 12), CvScalar(255, 255, 255), -1)
      m
