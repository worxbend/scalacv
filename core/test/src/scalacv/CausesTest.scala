package scalacv

import java.io.IOException

import scalacv.Rejects.interceptAny

/** The one rule for quoting a caught cause in an error detail, and [[Interrupts.rethrow]], which restores the
  * interrupt flag before rethrowing the caught interruption.
  */
class CausesTest extends munit.FunSuite:

  test("a cause with a message is quoted by its message"):
    assertEquals(Causes.describe(IOException("disk full")), "disk full")

  test("a cause with no message falls back to its class name, never the word null"):
    assertEquals(Causes.describe(IOException()), "java.io.IOException")

  test("an empty message falls back to toString, so a detail never ends in nothing"):
    assertEquals(Causes.describe(IOException("")), "java.io.IOException: ")

  test("Interrupts.rethrow restores the interrupt flag and rethrows the same exception"):
    val interruption = InterruptedException("stop")
    val thrown = interceptAny[InterruptedException](Interrupts.rethrow(interruption))
    try
      assert(thrown eq interruption)
      assert(Thread.currentThread().isInterrupted)
    finally Thread.interrupted(): Unit
