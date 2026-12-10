package scalacv

import scala.util.control.{ControlThrowable, NonFatal}

/** The one release-on-failure policy every allocation site shares.
  *
  * Between a bare native allocation and the caller taking ownership there is nobody to free the handle, so
  * each such site releases it itself when the work in between throws. Doing that by hand at every site is how
  * the sites drifted apart on the one hard question — which failure wins when the release throws too. This
  * object answers it once, with the same ranking `scala.util.Using` applies, so a release here cannot
  * disagree with [[Managed.use]].
  */
private[scalacv] object Cleanup:

  /** Runs `body`; if it throws, runs `release` and rethrows. The success path never calls `release`: on
    * success the result's new owner is responsible for it.
    */
  def releasingOnFailure[A](release: => Unit)(body: => A): A =
    try body
    catch case original: Throwable => rethrowAfterRelease(original)(release)

  /** Runs `release`, then throws `primary` — or, when the release throws as well, whichever of the two
    * [[preferFailure]] ranks higher, with the other suppressed on it.
    */
  def rethrowAfterRelease(primary: Throwable)(release: => Unit): Nothing =
    throw try
      release
      primary
    catch
      case secondary: Throwable =>
        preferFailure(primary, secondary)

  /** Ranks two failures the way `scala.util.Using` does. A higher score wins; on a tie `primary` wins. The
    * loser is suppressed on the winner, unless both are the same throwable.
    */
  def preferFailure(primary: Throwable, secondary: Throwable): Throwable =
    val winner = if severity(secondary) > severity(primary) then secondary else primary
    val loser = if winner eq secondary then primary else secondary
    if loser ne winner then winner.addSuppressed(loser)
    winner

  private def severity(thrown: Throwable): Int = thrown match
    case _: VirtualMachineError => 4
    case _: LinkageError => 3
    case _: InterruptedException | _: ThreadDeath => 2
    case _: ControlThrowable => 0
    case other if !NonFatal(other) => 1
    case _ => -1
