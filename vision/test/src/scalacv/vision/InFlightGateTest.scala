package scalacv.vision

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.{CountDownLatch, TimeUnit}

import scalacv.Rejects.interceptAny

import internal.InFlightGate

/** [[internal.InFlightGate]]: drain waits for every entered call, a refused entry is not counted, an
  * interrupted drain restores the thread's flag, and an uninterruptible drain outlasts an interrupt.
  */
class InFlightGateTest extends munit.FunSuite:

  test("drain runs at once when nothing is in flight"):
    val gate = InFlightGate()
    assertEquals(gate.drain(42), 42)

  test("drain waits until an entered call exits"):
    val gate = InFlightGate()
    gate.enter(())
    val drained = AtomicBoolean(false)
    val started = CountDownLatch(1)
    val drainer = Thread: () =>
      started.countDown()
      gate.drain(drained.set(true))
    drainer.setDaemon(true) // a broken gate must not keep the test JVM alive
    drainer.start()
    try
      started.await()
      drainer.join(200)
      assert(!drained.get, "drain must not run while a call is in flight")
    finally gate.exit()
    drainer.join(TimeUnit.SECONDS.toMillis(10))
    assert(drained.get, "drain must run once the call exits")

  test("an entry whose admit check throws is not counted"):
    val gate = InFlightGate()
    intercept[IllegalStateException](gate.enter(throw IllegalStateException("closed")))
    assertEquals(gate.drain("idle"), "idle")

  test("an interrupted drain rethrows InterruptedException with the interrupt flag restored"):
    val gate = InFlightGate()
    gate.enter(())
    Thread.currentThread().interrupt()
    try
      interceptAny[InterruptedException](gate.drain(())): Unit
      assert(Thread.currentThread().isInterrupted, "the interrupt flag must be restored")
    finally
      Thread.interrupted(): Unit
      gate.exit()

  test("an interrupted drainUninterruptibly keeps waiting, runs its body, then restores the interrupt flag"):
    val gate = InFlightGate()
    gate.enter(())
    val drained = AtomicBoolean(false)
    val flagAfter = AtomicBoolean(false)
    val started = CountDownLatch(1)
    val drainer = Thread: () =>
      started.countDown()
      gate.drainUninterruptibly(drained.set(true))
      flagAfter.set(Thread.currentThread().isInterrupted)
    drainer.setDaemon(true) // a broken gate must not keep the test JVM alive
    drainer.start()
    try
      started.await()
      drainer.interrupt()
      drainer.join(200)
      assert(!drained.get, "the body must not run while a call is in flight")
      assert(drainer.isAlive, "an interrupt must not abandon the wait")
    finally gate.exit()
    drainer.join(TimeUnit.SECONDS.toMillis(10))
    assert(drained.get, "the body must run once the call exits")
    assert(flagAfter.get, "the swallowed interrupt must be restored")

  test("exit without a matching enter throws IllegalStateException instead of underflowing"):
    val gate = InFlightGate()
    intercept[IllegalStateException](gate.exit())
