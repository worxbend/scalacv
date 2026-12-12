package scalacv.vision.internal

import scalacv.Interrupts

/** The lock and in-flight count a stateful vision object shares between its native work and its teardown.
  *
  * A call [[enter]]s under the lock, then does its native work outside it, then [[exit]]s. Teardown
  * [[drain]]s: it waits under the lock until no call is in flight, so it never frees a native handle that a
  * running call still reads, and never holds the lock across that native work. Each owner keeps its own state
  * (a `closed` flag, a buffer) and guards it with [[locked]], so the state and the count share one monitor.
  */
private[vision] final class InFlightGate:

  private val lock = new Object
  // Read and written only under `lock`.
  private var inFlight = 0

  /** Runs `body` under the lock. */
  def locked[A](body: => A): A = lock.synchronized(body)

  /** Runs `admit` under the lock, then counts one call in. If `admit` throws (say, the owner is closed), the
    * call is not counted and must not [[exit]].
    */
  def enter[A](admit: => A): A =
    lock.synchronized:
      val admitted = admit
      inFlight += 1
      admitted

  /** Counts one [[enter]]ed call out, waking any [[drain]] once none are left. */
  def exit(): Unit =
    lock.synchronized:
      if inFlight <= 0 then throw IllegalStateException("InFlightGate.exit without matching enter")
      inFlight -= 1
      if inFlight == 0 then lock.notifyAll()

  /** Waits under the lock until no call is in flight, then runs `body` still holding it.
    *
    * @throws java.lang.InterruptedException
    *   if the wait is interrupted; the thread's interrupt flag is restored first.
    */
  def drain[A](body: => A): A =
    try
      lock.synchronized:
        while inFlight > 0 do lock.wait()
        body
    catch case interrupted: InterruptedException => Interrupts.rethrow(interrupted)

  /** Like [[drain]], but an interrupt does not abandon the wait: teardown that gives up early strands the
    * native handles it exists to free. The interrupt is remembered, the wait goes on until no call is in
    * flight, `body` runs holding the lock, and the thread's interrupt flag is set again afterwards.
    *
    * For close paths only. Interruptible teardown (say, a reset) keeps [[drain]].
    */
  def drainUninterruptibly[A](body: => A): A =
    var interrupted = false
    try
      lock.synchronized:
        while inFlight > 0 do
          try lock.wait()
          catch case _: InterruptedException => interrupted = true
        body
    finally if interrupted then Thread.currentThread().interrupt()
