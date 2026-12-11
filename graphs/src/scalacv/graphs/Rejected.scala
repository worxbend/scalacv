package scalacv.graphs

/** Shared graphics preconditions: element-wise sequence checks whose message names the first rejected
  * element, and the finite/non-negative magnitude rules for radii and scales. A `require` message is by-name,
  * so the scan for the rejected element runs only after the check has already failed.
  */
private[graphs] object Rejected:

  /** `got <value> at index <i>` for the first element of `values` that fails `valid`. Call it only once
    * `values.forall(valid)` has failed, so such an element exists.
    */
  private def firstInvalid[A](values: Seq[A])(valid: A => Boolean): String =
    val index = values.indexWhere(value => !valid(value))
    s"got ${values(index)} at index $index"

  /** Requires every element of `values` to pass `valid`; the failure message is `"<what>, got <value> at
    * index <i>"` for the first element that does not.
    *
    * @throws IllegalArgumentException
    *   if some element fails `valid`.
    */
  def requireAll[A](values: Seq[A], what: String)(valid: A => Boolean): Unit =
    require(values.forall(valid), s"$what, ${firstInvalid(values)(valid)}")

  /** Requires a shape radius to be finite and non-negative.
    *
    * @throws IllegalArgumentException
    *   if `radius` is negative or not finite.
    */
  def requireRadius(radius: Double): Unit =
    require(isNonNegativeFinite(radius), s"radius must be finite and non-negative, got $radius")

  /** Whether `value` is a finite, non-negative magnitude such as a radius or a scale. */
  def isNonNegativeFinite(value: Double): Boolean = value.isFinite && value >= 0
