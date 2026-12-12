package scalacv

/** An immutable rigid mapping between two 3D coordinate frames.
  *
  * Rotation is row-major and points are column vectors: `x_destination = R * x_source + t`. Coordinates and
  * translation use the same caller-chosen units. There are no native resources to release. The rotation must
  * be finite, 3×3, orthonormal and have determinant +1 (absolute tolerance `1e-8`); translation must contain
  * three finite values. Invalid construction, including `copy`, throws `IllegalArgumentException`. Inputs are
  * immutable Scala sequences, not native matrix handles. [[RigidTransform.apply]] copies both arguments into
  * `Vector`s, so a `Seq` over mutable storage cannot be edited after validation; `copy` stores its arguments
  * by reference.
  */
final case class RigidTransform(rotation: Seq[Seq[Double]], translation: Seq[Double]):
  RigidTransform.validate(rotation, translation)

  /** Length of the translation in its own units, using a norm that avoids squaring overflow/underflow. */
  def translationNorm: Double = RigidTransform.norm(translation(0), translation(1), translation(2))

  /** The principal Rodrigues rotation vector, with length in `[0, pi]` radians.
    *
    * At exactly pi the axis sign is ambiguous; only the represented rotation is guaranteed to round-trip. A
    * largest-component quaternion extraction avoids dividing by sin(angle) near zero or pi.
    */
  def rotationVector: Seq[Double] =
    val r = rotation
    val trace = r(0)(0) + r(1)(1) + r(2)(2)
    val (w, x, y, z) =
      if trace >= 0.0 then
        val s = 2.0 * math.sqrt(1.0 + trace)
        (s / 4.0, (r(2)(1) - r(1)(2)) / s, (r(0)(2) - r(2)(0)) / s, (r(1)(0) - r(0)(1)) / s)
      else if r(0)(0) >= r(1)(1) && r(0)(0) >= r(2)(2) then
        val s = 2.0 * math.sqrt(1.0 + r(0)(0) - r(1)(1) - r(2)(2))
        ((r(2)(1) - r(1)(2)) / s, s / 4.0, (r(0)(1) + r(1)(0)) / s, (r(0)(2) + r(2)(0)) / s)
      else if r(1)(1) >= r(2)(2) then
        val s = 2.0 * math.sqrt(1.0 + r(1)(1) - r(0)(0) - r(2)(2))
        ((r(0)(2) - r(2)(0)) / s, (r(0)(1) + r(1)(0)) / s, s / 4.0, (r(1)(2) + r(2)(1)) / s)
      else
        val s = 2.0 * math.sqrt(1.0 + r(2)(2) - r(0)(0) - r(1)(1))
        ((r(1)(0) - r(0)(1)) / s, (r(0)(2) + r(2)(0)) / s, (r(1)(2) + r(2)(1)) / s, s / 4.0)
    val sineHalf = RigidTransform.norm(x, y, z)
    if sineHalf == 0.0 then Vector(0.0, 0.0, 0.0)
    else
      val sign = if w < 0.0 then -1.0 else 1.0
      val scale = sign * 2.0 * math.atan2(sineHalf, math.abs(w)) / sineHalf
      Vector(x * scale, y * scale, z * scale)

  /** Applies `other` first, then this transform, like function composition.
    *
    * If `other` maps A → B and this transform maps B → C, the result maps A → C: rotation `R_this * R_other`,
    * translation `R_this * t_other + t_this`. Computed rotations are re-orthonormalized to prevent accepted
    * input rounding from accumulating beyond the construction tolerance. Frames and units must agree at B; in
    * particular, a monocular unit direction is not a metric baseline. A non-finite computed translation is
    * rejected, just like a non-finite input.
    */
  def compose(other: RigidTransform): RigidTransform =
    val shifted = transformPoint(Point3(other.translation(0), other.translation(1), other.translation(2)))
    val otherColumns = Vector.tabulate(3)(j => Vector.tabulate(3)(k => other.rotation(k)(j)))
    val composed = Vector.tabulate(3, 3)((i, j) => RigidTransform.dot(rotation(i), otherColumns(j)))
    RigidTransform(RigidTransform.orthonormalized(composed), Vector(shifted.x, shifted.y, shifted.z))

  /** Reverses this mapping: rotation `Rᵀ`, translation `-Rᵀ * t`, from destination back to source. The
    * computed rotation is re-orthonormalized within input rounding precision; translation uses that corrected
    * rotation. This prevents a valid approximate input from failing the inverse's validation.
    */
  def inverse: RigidTransform =
    val reversed = RigidTransform.orthonormalized(Vector.tabulate(3, 3)((i, j) => rotation(j)(i)))
    RigidTransform(
      reversed,
      Vector.tabulate(3)(i => -RigidTransform.dot(reversed(i), translation))
    )

  /** Maps a point from the source frame into the destination frame, including translation. */
  def transformPoint(point: Point3): Point3 =
    val p = Vector(point.x, point.y, point.z)
    Point3(
      RigidTransform.dot(rotation(0), p) + translation(0),
      RigidTransform.dot(rotation(1), p) + translation(1),
      RigidTransform.dot(rotation(2), p) + translation(2)
    )

object RigidTransform:

  private val RotationTolerance = 1e-8

  /** The dot product of two 3-vectors, summed left to right so results stay bit-identical everywhere. */
  private[scalacv] def dot(a: Seq[Double], b: Seq[Double]): Double = a(0) * b(0) + a(1) * b(1) + a(2) * b(2)

  /** The right-handed cross product `a × b` of two 3-vectors. */
  private[scalacv] def cross(a: Seq[Double], b: Seq[Double]): Vector[Double] =
    Vector(a(1) * b(2) - a(2) * b(1), a(2) * b(0) - a(0) * b(2), a(0) * b(1) - a(1) * b(0))

  /** The Euclidean length of `(x, y, z)`, through `hypot` so squaring cannot overflow or underflow. */
  private inline def norm(x: Double, y: Double, z: Double): Double = math.hypot(math.hypot(x, y), z)

  /** Builds and validates a transform, copying both sequences so later edits to the caller's storage cannot
    * bypass the construction-time checks. `Vector.toVector` is the identity, so the common path allocates
    * nothing.
    */
  def apply(rotation: Seq[Seq[Double]], translation: Seq[Double]): RigidTransform =
    new RigidTransform(rotation.map(_.toVector).toVector, translation.toVector)

  /** Gram–Schmidt on computed near-rotation rows, followed by a right-handed cross product. Inputs come only
    * from accepted rotations or their products, so the rows are finite and far from degenerate. Never use
    * this to accept invalid user input: construction still validates the original matrix.
    */
  private def orthonormalized(rotation: Seq[Seq[Double]]): Seq[Seq[Double]] =
    def normalized(row: Seq[Double]): Seq[Double] =
      val length = norm(row(0), row(1), row(2))
      row.map(_ / length)
    val first = normalized(rotation(0))
    val projection = dot(first, rotation(1))
    val second = normalized(rotation(1).zip(first).map((value, axis) => value - projection * axis))
    val third = normalized(cross(first, second))
    Vector(first, second, third)

  private def validate(rotation: Seq[Seq[Double]], translation: Seq[Double]): Unit =
    require(
      rotation.sizeIs == 3 && rotation.forall(_.sizeIs == 3),
      s"rotation must be a 3×3 matrix, got row sizes ${rotation.map(_.size)}"
    )
    require(translation.sizeIs == 3, s"translation must contain three values, got $translation")
    require(rotation.forall(_.forall(_.isFinite)), s"rotation values must be finite, got $rotation")
    require(translation.forall(_.isFinite), s"translation values must be finite, got $translation")
    for
      i <- 0 until 3
      j <- i until 3
    do
      val expected = if i == j then 1.0 else 0.0
      val deviation = math.abs(dot(rotation(i), rotation(j)) - expected)
      require(
        deviation <= RotationTolerance,
        s"rotation must be orthonormal, rows $i and $j deviate by $deviation (tolerance $RotationTolerance)"
      )
    val determinant =
      rotation(0)(0) * (rotation(1)(1) * rotation(2)(2) - rotation(1)(2) * rotation(2)(1)) -
        rotation(0)(1) * (rotation(1)(0) * rotation(2)(2) - rotation(1)(2) * rotation(2)(0)) +
        rotation(0)(2) * (rotation(1)(0) * rotation(2)(1) - rotation(1)(1) * rotation(2)(0))
    require(
      math.abs(determinant - 1.0) <= RotationTolerance,
      s"rotation must have determinant +1, got $determinant (tolerance $RotationTolerance)"
    )

  /** Builds a transform from a Rodrigues vector: direction is the right-handed axis, length is radians.
    *
    * Conversion is pure Scala, including very small angles; no OpenCV library needs to be loaded. Both
    * vectors must have three finite components, and the rotation-vector length must be finite.
    */
  def fromRotationVector(rvec: Seq[Double], translation: Seq[Double]): RigidTransform =
    require(rvec.sizeIs == 3, s"a rotation vector must contain three values, got $rvec")
    require(rvec.forall(_.isFinite), s"rotation vector values must be finite, got $rvec")
    val angle = norm(rvec(0), rvec(1), rvec(2))
    require(angle.isFinite, "rotation vector length must be finite")
    if angle == 0.0 then RigidTransform(identity.rotation, translation)
    else
      val x = rvec(0) / angle
      val y = rvec(1) / angle
      val z = rvec(2) / angle
      val sine = math.sin(angle)
      val cosine = math.cos(angle)
      // 1 - cos(angle) loses the quadratic term near zero; this half-angle form does not.
      val halfSine = math.sin(angle / 2.0)
      val complement = 2.0 * halfSine * halfSine
      RigidTransform(
        Vector(
          Vector(cosine + x * x * complement, x * y * complement - z * sine, x * z * complement + y * sine),
          Vector(y * x * complement + z * sine, cosine + y * y * complement, y * z * complement - x * sine),
          Vector(z * x * complement - y * sine, z * y * complement + x * sine, cosine + z * z * complement)
        ),
        translation
      )

  /** The mapping that leaves every point unchanged. */
  val identity: RigidTransform = RigidTransform(
    Vector(Vector(1.0, 0.0, 0.0), Vector(0.0, 1.0, 0.0), Vector(0.0, 0.0, 1.0)),
    Vector(0.0, 0.0, 0.0)
  )
