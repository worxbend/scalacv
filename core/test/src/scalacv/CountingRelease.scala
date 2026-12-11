package scalacv

import java.util.concurrent.atomic.AtomicInteger

/** A [[Releasable]] test double that counts every release call, then delegates to `underlying`.
  *
  * The count is taken before `underlying` runs, so a release that throws is still counted. The counter is
  * atomic, so threads racing on one handle can share a single instance.
  */
final class CountingRelease[A](underlying: A => Unit = (_: A) => ()) extends Releasable[A]:
  private val calls = AtomicInteger(0)

  /** How many times [[release]] has been called. */
  def count: Int = calls.get

  override def release(a: A): Unit =
    calls.incrementAndGet(): Unit
    underlying(a)
