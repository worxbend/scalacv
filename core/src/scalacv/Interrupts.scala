package scalacv

import java.io.IOException

/** How a caught interruption leaves the library, in one place. */
private[scalacv] object Interrupts:

  /** The interrupt-shaped `IOException`s a blocking file or channel operation throws when cancelled. */
  type InterruptedIo = java.io.InterruptedIOException | java.nio.channels.ClosedByInterruptException

  /** The interrupt-shaped `IOException`s acquiring a file lock throws when cancelled. */
  type InterruptedLock =
    java.nio.channels.FileLockInterruptionException | java.nio.channels.ClosedByInterruptException

  /** Restores the thread's interrupt flag, then rethrows `interruption` unchanged.
    *
    * Catching an `InterruptedException` — or an interrupt-shaped `IOException` such as
    * `ClosedByInterruptException` — clears the flag, so a caller further up that polls it would otherwise
    * never learn it was cancelled.
    */
  def rethrow(interruption: InterruptedException | IOException): Nothing =
    Thread.currentThread().interrupt()
    throw interruption

  /** Rethrows an interrupt-shaped `cause` as an `InterruptedException` carrying it as its cause, restoring
    * the thread's interrupt flag through [[rethrow]].
    */
  def rethrowAsInterrupted(cause: IOException): Nothing =
    val interrupted = new InterruptedException("model cache operation interrupted")
    interrupted.initCause(cause): Unit
    Interrupts.rethrow(interrupted)
