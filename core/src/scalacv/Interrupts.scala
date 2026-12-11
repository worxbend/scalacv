package scalacv

import java.io.IOException

/** How a caught interruption leaves the library, in one place. */
private[scalacv] object Interrupts:

  /** Restores the thread's interrupt flag, then rethrows `interruption` unchanged.
    *
    * Catching an `InterruptedException` — or an interrupt-shaped `IOException` such as
    * `ClosedByInterruptException` — clears the flag, so a caller further up that polls it would otherwise
    * never learn it was cancelled.
    */
  def rethrow(interruption: InterruptedException | IOException): Nothing =
    Thread.currentThread().interrupt()
    throw interruption
