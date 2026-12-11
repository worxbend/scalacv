package scalacv.vision.internal

import scalacv.Thickness

/** The one drawing style every annotation verb in this module shares, so the overlays read as one family. */
private[vision] object Overlay:

  /** The line width of axes, cube edges and skeleton bones. */
  val Stroke: Thickness.Stroke = Thickness.Stroke(2)

  /** How far, in pixels, a label sits above the top edge of the box it names. */
  inline val LabelLift = 5

  /** The Hershey font scale of a label. */
  inline val LabelScale = 0.5

  /** The radius, in pixels, of a face-landmark dot. */
  inline val LandmarkRadius = 2

  /** The radius, in pixels, of a pose-joint dot. */
  inline val JointRadius = 3
