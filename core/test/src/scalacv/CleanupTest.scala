package scalacv

import java.util.concurrent.atomic.AtomicBoolean

import scala.collection.mutable.{ArrayBuffer, ListBuffer}
import scala.util.control.ControlThrowable

import scalacv.Rejects.interceptAny

/** The [[Cleanup]] release policies: [[Cleanup.producing]], the rollback guard for an owned value a body
  * wraps before returning; [[Cleanup.releasingUnlessRight]], which hands a `Right` to its new owner;
  * [[Cleanup.releasingOnFailure]] and [[Cleanup.releasingAfter]], a `finally` that cannot mask the body's
  * failure; [[Cleanup.releaseEach]] and [[Cleanup.releasingEachAfter]], which release every item even when
  * one release throws; and the [[Cleanup.preferFailure]] ranking they all share.
  */
class CleanupTest extends munit.FunSuite:

  private final class Probe

  private def wrapKept(keep: Probe => Probe, probe: Probe): Either[String, Probe] = Right(keep(probe))

  test("producing returns the body's wrapped result without releasing the kept value"):
    val probe = Probe()
    val releases = CountingRelease[Probe]()
    val result = Cleanup.producing[Probe, Either[String, Probe]](releases.release)(wrapKept(_, probe))
    assertEquals(result, Right(probe))
    assertEquals(releases.count, 0)

  test("producing releases a kept value when the body throws after keeping it"):
    val probe = Probe()
    val releases = CountingRelease[Probe]()
    val scratchFailure = IllegalStateException("scratch release failed")
    val thrown = intercept[IllegalStateException]:
      Cleanup.producing[Probe, Either[String, Probe]](releases.release): keep =>
        wrapKept(keep, probe)
        throw scratchFailure
    assert(thrown eq scratchFailure)
    assertEquals(releases.count, 1)

  test("producing propagates the failure unchanged when nothing was kept"):
    val bodyFailure = IllegalArgumentException("bad input")
    val releases = CountingRelease[Probe]()
    val thrown = intercept[IllegalArgumentException]:
      Cleanup.producing[Probe, Either[String, Probe]](releases.release)(_ => throw bodyFailure)
    assert(thrown eq bodyFailure)
    assertEquals(releases.count, 0)

  test("producing suppresses a throwing release on the primary failure"):
    val bodyFailure = IllegalStateException("scratch release failed")
    val releaseFailure = IllegalArgumentException("release failed")
    val thrown = intercept[IllegalStateException]:
      Cleanup.producing[Probe, Either[String, Probe]](_ => throw releaseFailure): keep =>
        wrapKept(keep, Probe())
        throw bodyFailure
    assert(thrown eq bodyFailure)
    assertEquals(thrown.getSuppressed.toSeq, Seq(releaseFailure))

  test("releasingUnlessRight does not release on a Right"):
    val releases = CountingRelease[Unit]()
    assertEquals(Cleanup.releasingUnlessRight(releases.release(()))(Right(1)), Right(1))
    assertEquals(releases.count, 0)

  test("releasingUnlessRight releases once on a Left and returns that same Left"):
    val releases = CountingRelease[Unit]()
    val left = Left("refused")
    val outcome = Cleanup.releasingUnlessRight(releases.release(()))(left)
    assert(outcome eq left)
    assertEquals(releases.count, 1)

  test("releasingUnlessRight releases once and rethrows the same failure"):
    val releases = CountingRelease[Unit]()
    val bodyFailure = IllegalStateException("body failed")
    val thrown = intercept[IllegalStateException]:
      Cleanup.releasingUnlessRight[String, Int](releases.release(()))(throw bodyFailure)
    assert(thrown eq bodyFailure)
    assertEquals(releases.count, 1)

  test("releasingUnlessRight keeps the body failure when the release throws too"):
    val body = IllegalArgumentException("body")
    val cleanup = IllegalStateException("release")
    val observed = intercept[IllegalArgumentException]:
      Cleanup.releasingUnlessRight[String, Int](throw cleanup)(throw body)
    assert(observed eq body)
    assertEquals(body.getSuppressed.toSeq, Seq(cleanup))

  test("releasingUnlessRight suppresses a Throwable Left on the release failure it propagates"):
    val refusal = CvError.DecodeFailed("frame.png", "refused")
    val releaseFailure = RuntimeException("release failed")
    val thrown = intercept[RuntimeException]:
      Cleanup.releasingUnlessRight[CvError, Int](throw releaseFailure)(Left(refusal))
    assert(thrown eq releaseFailure)
    assertEquals(thrown.getSuppressed.toSeq, Seq[Throwable](refusal))

  test("releasingUnlessRight propagates the release failure bare after a non-Throwable Left"):
    val releaseFailure = RuntimeException("release failed")
    val thrown = intercept[RuntimeException]:
      Cleanup.releasingUnlessRight[Unit, Int](throw releaseFailure)(Left(()))
    assert(thrown eq releaseFailure)
    assertEquals(thrown.getSuppressed.toSeq, Seq.empty[Throwable])

  test("releasingAfter releases once after a successful body and returns its result"):
    val releases = CountingRelease[Unit]()
    assertEquals(Cleanup.releasingAfter(releases.release(()))(42), 42)
    assertEquals(releases.count, 1)

  test("releasingAfter propagates a release failure after a successful body"):
    val releaseFailure = IllegalStateException("release failed")
    val thrown = intercept[IllegalStateException](Cleanup.releasingAfter(throw releaseFailure)(1))
    assert(thrown eq releaseFailure)

  test("releasingAfter suppresses a release failure onto the body failure, releasing once"):
    val body = IllegalArgumentException("body")
    val cleanup = IllegalStateException("release")
    val releases = CountingRelease[Unit](_ => throw cleanup)
    val observed = intercept[IllegalArgumentException]:
      Cleanup.releasingAfter(releases.release(()))(throw body)
    assert(observed eq body)
    assertEquals(releases.count, 1)
    assertEquals(body.getSuppressed.toSeq, Seq(cleanup))

  test("releasingEachAfter releases every item after a successful body"):
    val released = ArrayBuffer.empty[Int]
    assertEquals(Cleanup.releasingEachAfter(Seq(1, 2, 3))(released += _)("done"), "done")
    assertEquals(released.toSeq, Seq(1, 2, 3))

  test("releasingEachAfter evaluates its items after the body"):
    val filled = ListBuffer.empty[String]
    val released = ListBuffer.empty[String]
    Cleanup.releasingEachAfter(filled.toList)(released += _)(filled += "a" += "b")
    assertEquals(released.toList, List("a", "b"))

  test("releasingEachAfter releases every item when the first release throws"):
    val releaseFailure = IllegalStateException("first release failed")
    val released = ListBuffer.empty[String]
    def release(item: String): Unit =
      released += item
      if item == "a" then throw releaseFailure
    val thrown =
      intercept[IllegalStateException](Cleanup.releasingEachAfter(List("a", "b", "c"))(release)(()))
    assert(thrown eq releaseFailure)
    assertEquals(released.toList, List("a", "b", "c"))

  test("releasingEachAfter releases every item on a body failure, suppressing a release failure on it"):
    val body = IllegalArgumentException("body")
    val cleanup = IllegalStateException("release 2")
    val released = ArrayBuffer.empty[Int]
    val observed = intercept[IllegalArgumentException]:
      Cleanup.releasingEachAfter(Seq(1, 2, 3)) { i =>
        released += i
        if i == 2 then throw cleanup
      }(throw body)
    assert(observed eq body)
    assertEquals(released.toSeq, Seq(1, 2, 3))
    assertEquals(body.getSuppressed.toSeq, Seq(cleanup))

  test("releasingOnFailure leaves the result unreleased on success"):
    val releases = CountingRelease[Unit]()
    val result = Cleanup.releasingOnFailure(releases.release(()))("owned")
    assertEquals(result, "owned")
    assertEquals(releases.count, 0)

  test("releasingOnFailure releases once and rethrows the body failure"):
    val failure = IllegalStateException("body")
    val releases = CountingRelease[Unit]()
    val observed = intercept[IllegalStateException]:
      Cleanup.releasingOnFailure(releases.release(()))(throw failure)
    assert(observed eq failure)
    assertEquals(releases.count, 1)
    assertEquals(observed.getSuppressed.toSeq, Seq.empty)

  test("releasingOnFailure suppresses a throwing release on the body failure"):
    val body = IllegalArgumentException("body")
    val cleanup = IllegalStateException("release")
    val releases = CountingRelease[Unit](_ => throw cleanup)
    val observed = intercept[IllegalArgumentException]:
      Cleanup.releasingOnFailure(releases.release(()))(throw body)
    assert(observed eq body)
    assertEquals(releases.count, 1)
    assertEquals(body.getSuppressed.toSeq, Seq(cleanup))

  test("releaseEach releases every item even when one throws, and returns the ranked failure"):
    val released = ArrayBuffer.empty[Int]
    val ordinary = IllegalStateException("release 1")
    val linkage = LinkageError("release 3")
    val winner = Cleanup.releaseEach(Seq(0, 1, 2, 3, 4)): i =>
      released += i
      if i == 1 then throw ordinary
      if i == 3 then throw linkage
    assertEquals(released.toSeq, Seq(0, 1, 2, 3, 4))
    assert(winner.exists(_ eq linkage), s"winner $winner")
    assertEquals(linkage.getSuppressed.toSeq, Seq(ordinary))

  test("releaseEach keeps an in-flight primary over an ordinary release failure"):
    val primary = IllegalArgumentException("body")
    val cleanup = IllegalStateException("release")
    val winner = Cleanup.releaseEach(Seq(()), Some(primary))(_ => throw cleanup)
    assert(winner.exists(_ eq primary), s"winner $winner")
    assertEquals(primary.getSuppressed.toSeq, Seq(cleanup))

  test("releaseEach answers None when nothing failed, and releaseAll throws the ranked failure"):
    assertEquals(Cleanup.releaseEach(Seq(1, 2))(_ => ()), None)
    val failure = IllegalStateException("release")
    val attempts = CountingRelease[Int](_ => throw failure)
    val observed = intercept[IllegalStateException](Cleanup.releaseAll(Seq(1, 2))(attempts.release))
    assert(observed eq failure)
    assertEquals(attempts.count, 2)

  test("rethrowAfterRelease keeps the fill failure when release throws"):
    val primary = IllegalArgumentException("fill")
    val cleanup = RuntimeException("release")
    val released = new AtomicBoolean
    val observed = intercept[IllegalArgumentException]:
      rethrow(primary):
        released.set(true)
        throw cleanup
    assert(released.get)
    assert(observed eq primary)
    assertEquals(observed.getSuppressed.toSeq, Seq(cleanup))

  test("rethrowAfterRelease lets a fatal release replace the fill failure"):
    val primary = IllegalArgumentException("fill")
    val fatal = new LinkageError("release")
    val observed = interceptAny[LinkageError](rethrow(primary)(throw fatal))
    assert(observed eq fatal)
    assertEquals(fatal.getSuppressed.toSeq, Seq(primary))

  test("preferFailure suppresses an ordinary release failure on the fill failure"):
    val primary = IllegalArgumentException("fill")
    val cleanup = RuntimeException("release")
    val observed = prefer(primary, cleanup)
    assert(observed eq primary)
    assertEquals(observed.getSuppressed.toSeq, Seq(cleanup))
    val same = prefer(primary, primary)
    assert(same eq primary)
    assertEquals(primary.getSuppressed.toSeq, Seq(cleanup))

  test("preferFailure lets a LinkageError release replace an interrupted fill"):
    val fill = new InterruptedException("fill")
    val link = new LinkageError("release")
    val observed = prefer(fill, link)
    assert(observed eq link)
    assertEquals(link.getSuppressed.toSeq, Seq(fill))

  test("preferFailure lets a virtual-machine release replace a LinkageError fill"):
    val fill = new LinkageError("fill")
    val release = new OutOfMemoryError("release")
    val observed = prefer(fill, release)
    assert(observed eq release)
    assertEquals(release.getSuppressed.toSeq, Seq(fill))

  test("preferFailure lets a control-flow release replace an ordinary fill"):
    final class ProbeControl extends ControlThrowable
    val fill = new RuntimeException("fill")
    val control = new ProbeControl
    val observed = prefer(fill, control)
    assert(observed eq control)
    // Suppression is disabled on ControlThrowable, so Using discards the lesser failure instead of attaching it.
    assertEquals(control.getSuppressed.toSeq, Seq.empty)
    assertEquals(fill.getSuppressed.toSeq, Seq.empty)

  private def prefer(primary: Throwable, secondary: Throwable): Throwable =
    Cleanup.preferFailure(primary, secondary)

  private def rethrow(primary: Throwable)(release: => Unit): Nothing =
    Cleanup.rethrowAfterRelease(primary)(release)
