package scalacv.graphs

import scalacv.Point

/** Message fragments that name the value a sequence precondition rejected. A `require` message is by-name, so
  * the scan runs only after the check has already failed.
  */
private[graphs] object Rejected:

  /** True when both coordinates are finite. */
  def finite(point: Point): Boolean = point.x.isFinite && point.y.isFinite

  /** `got <value> at index <i>` for the first element of `values` that fails `valid`. Call it only once
    * `values.forall(valid)` has failed, so such an element exists.
    */
  def firstInvalid[A](values: Seq[A])(valid: A => Boolean): String =
    val index = values.indexWhere(value => !valid(value))
    s"got ${values(index)} at index $index"
