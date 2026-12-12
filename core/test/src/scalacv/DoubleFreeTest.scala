package scalacv

import java.lang.ref.{Reference, ReferenceQueue, WeakReference}
import java.util.concurrent.TimeUnit

import org.opencv.dnn.Net
import org.opencv.objdetect.{ArucoDetector, CascadeClassifier, QRCodeDetector}

/** Guards against the double free that every handle type is born with.
  *
  * The 185 `org.opencv.*` types that have no public `release()` all carry
  * `protected void finalize() { delete(this.nativeObj); }` — unconditional. So freeing one through
  * [[Releasable.nativeHandle]] and then dropping it means `delete` runs twice on the same address: once from
  * us, once from the finalizer thread whenever the collector next runs.
  *
  * That does not fail here. It corrupts the heap and takes the JVM down somewhere else entirely, with
  * `double free or corruption` or a SIGSEGV and no Java stack trace — which is exactly how it was found, in
  * an unrelated suite. `Managed`'s compare-and-set is no defence: it makes *our* release idempotent and knows
  * nothing about another thread's finalizer.
  *
  * So the assertion is simply that the JVM is still alive at the end. A test that cannot report its own
  * failure is unusual, but this is the shape the bug has: if the guard regresses, this suite's worker dies
  * without writing a result and the run goes red anyway.
  */
class DoubleFreeTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private given Releasable[CascadeClassifier] = Releasable.nativeHandle
  private given Releasable[QRCodeDetector] = Releasable.nativeHandle
  private given Releasable[ArucoDetector] = Releasable.nativeHandle
  private given Releasable[Net] = Releasable.nativeHandle

  /** Allocates, tracks, and immediately releases one native handle, verifying its `nativeObj` is zeroed. */
  private def releaseAndTrack[A <: AnyRef](
      make: () => A,
      nativeAddr: A => Long,
      queue: ReferenceQueue[A]
  )(using Releasable[A]): WeakReference[A] =
    val instance = make()
    val ref = new WeakReference(instance, queue)
    Managed(instance).release()
    assertEquals(nativeAddr(instance), 0L, "release must zero nativeObj so finalize() deletes nullptr")
    ref

  /** Drives GC and finalization until every tracked reference has been enqueued onto `queue`. */
  private def awaitFinalization[A](queue: ReferenceQueue[A], refs: Seq[WeakReference[A]]): Unit =
    var collected = 0
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L)
    while collected < refs.size && System.nanoTime() < deadline do
      System.gc()
      System.runFinalization()
      while collected < refs.size && queue.poll() != null do collected += 1
      if collected < refs.size && queue.remove(50L) != null then
        collected += 1
        while collected < refs.size && queue.poll() != null do collected += 1
    System.runFinalization()
    Reference.reachabilityFence(refs)
    assertEquals(collected, refs.size, s"expected GC to enqueue all ${refs.size} released handles")

  /** Enough allocations to make the collector run, and a ReferenceQueue sentinel confirming finalizers
    * drained while the test is still in scope rather than after the JVM has moved on.
    */
  private def churn[A <: AnyRef](make: () => A, nativeAddr: A => Long)(using Releasable[A]): Unit =
    val queue = new ReferenceQueue[A]
    val refs = (0 until 300).map: i =>
      val ref = releaseAndTrack(make, nativeAddr, queue)
      if i % 50 == 49 then
        System.gc()
        System.runFinalization()
      ref
    awaitFinalization(queue, refs)

  test("releasing 300 CascadeClassifiers does not double-free"):
    churn(() => CascadeClassifier(), _.getNativeObjAddr)

  test("releasing 300 QRCodeDetectors does not double-free"):
    churn(() => QRCodeDetector(), _.getNativeObjAddr)

  test("releasing 300 ArucoDetectors does not double-free"):
    churn(() => ArucoDetector(), _.getNativeObjAddr)

  test("releasing 300 Nets does not double-free"):
    churn(() => Net(), _.getNativeObjAddr)

  test("the disarm actually zeroes nativeObj, which is what makes the finalizer harmless"):
    // The mechanism, asserted directly rather than inferred from survival — so a regression is
    // reported as a failed assertion rather than only as a dead worker.
    val c = CascadeClassifier()
    assert(c.getNativeObjAddr != 0L, "a fresh CascadeClassifier should hold a pointer")
    Managed(c).release()
    assertEquals(c.getNativeObjAddr, 0L, "release must zero nativeObj so finalize() deletes nullptr")
