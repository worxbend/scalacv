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

  /** Runs `body`, then `release` whatever happened: a `finally` that cannot mask the body's failure. When
    * both throw, [[preferFailure]] ranks them, so an ordinary release failure is suppressed on the body's
    * failure instead of replacing it. After a successful body a release failure propagates.
    */
  def releasingAfter[A](release: => Unit)(body: => A): A =
    val result = releasingOnFailure(release)(body)
    release
    result

  /** Runs `body` and calls `release` unless it returned a `Right`: on a throw (ranked as in
    * [[releasingOnFailure]]) and on a `Left`. A `Right` hands the resource to its new owner. A release that
    * throws after a `Left` propagates, carrying the `Left`'s error as suppressed when that error is a
    * `Throwable`, so the reason the body refused is not lost.
    */
  def releasingUnlessRight[E, A](release: => Unit)(body: => Either[E, A]): Either[E, A] =
    val outcome = releasingOnFailure(release)(body)
    outcome.left.foreach(releaseAfterLeft(_)(release))
    outcome

  private def releaseAfterLeft[E](error: E)(release: => Unit): Unit =
    try release
    catch
      case failure: Throwable =>
        // `E` is unconstrained, so it is widened to `Matchable` for the type test; no value is converted.
        error.asInstanceOf[Matchable] match
          case lost: Throwable if lost ne failure => failure.addSuppressed(lost)
          case _ => ()
        throw failure

  /** Runs `body`, handing it a `keep` callback for the owned value it produces. When `body` throws after a
    * value was kept — the cleanup that follows producing it failed — that value is released too, ranked by
    * [[rethrowAfterRelease]], instead of being stranded. Nothing kept: the failure propagates as it is. The
    * result type is free, so a body may wrap the kept value (in an `Either`, say) before returning it.
    */
  def producing[A, B](release: A => Unit)(body: (A => A) => B): B =
    var kept: Option[A] = None
    try
      body: produced =>
        kept = Some(produced)
        produced
    catch
      case error: Throwable =>
        kept match
          case Some(produced) => rethrowAfterRelease(error)(release(produced))
          case None => throw error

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

  /** Releases every item in order, even after one release throws, and returns the failure that should
    * propagate: `primary` and every release failure folded together by [[preferFailure]], or `None` when
    * there was no `primary` and every release succeeded. The caller decides what to do with the winner — a
    * winner that is `primary` itself means the in-flight failure still stands.
    */
  def releaseEach[A](items: IterableOnce[A], primary: Option[Throwable] = None)(
      release: A => Unit
  ): Option[Throwable] =
    items.iterator.foldLeft(primary): (ranked, item) =>
      try
        release(item)
        ranked
      catch
        case failure: Throwable =>
          Some(ranked.fold(failure)(preferFailure(_, failure)))

  /** Runs `body`, then releases every item in order whatever happened. On a throw the in-flight failure and
    * every release failure are ranked by [[releaseEach]] and the winner propagates; after a successful body
    * the highest-ranked release failure propagates, as in [[releaseAll]]. `items` is evaluated after `body`,
    * once, so it sees whatever `body` filled in.
    */
  def releasingEachAfter[A, B](items: => IterableOnce[A])(release: A => Unit)(body: => B): B =
    val result =
      try body
      catch
        case thrown: Throwable =>
          val snapshot =
            try items
            catch case itemsFailure: Throwable => throw preferFailure(thrown, itemsFailure)
          throw releaseEach(snapshot, Some(thrown))(release).getOrElse(thrown)
    releaseAll(items)(release)
    result

  /** Releases every item in order, then throws the highest-ranked release failure, if any. */
  def releaseAll[A](items: IterableOnce[A])(release: A => Unit): Unit =
    releaseEach(items)(release).foreach(failure => throw failure)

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
