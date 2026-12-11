package scalacv

import scalacv.vision.FaceEmbedding

/** Value fixtures shared by the vision suites. */
object VisionFixtures:

  /** A face embedding with exactly `xs` as its components. */
  def embedding(xs: Float*): FaceEmbedding = FaceEmbedding(xs.toVector)

/** A four-coefficient distortion vector that throws `failure(index)` on any read once [[arm]] has run.
  *
  * `Intrinsics` validates finite coefficients when it is built, so arm this only after building one. From
  * then on the first read fails, which is the instant `Intrinsics.distCoeffs` splats the vector into its
  * native `MatOfDouble`: a stand-in for a native allocation failure that a 72-byte Mat cannot be made to
  * raise on demand, and proof that a path never reads the coefficients at all.
  */
final class ExplodingDistortion(failure: Int => Throwable) extends scala.collection.immutable.Seq[Double]:
  private var armed = false

  /** From now on every read throws. */
  def arm(): Unit = armed = true

  def length: Int = 4
  override def isEmpty: Boolean = false
  def apply(index: Int): Double = if armed then throw failure(index) else 0.01
  def iterator: Iterator[Double] = Iterator.range(0, length).map(apply)
