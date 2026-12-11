package scalacv

/** The [[Cleanup]] release policies: [[Cleanup.producing]], the rollback guard for an owned value a body
  * wraps before returning; [[Cleanup.releasingUnlessRight]], which hands a `Right` to its new owner;
  * [[Cleanup.releasingAfter]], a `finally` that cannot mask the body's failure; and
  * [[Cleanup.releasingEachAfter]], which releases every item even when one release throws.
  */
class CleanupTest extends munit.FunSuite:

  private final class Probe:
    var releases = 0

  private def wrapKept(keep: Probe => Probe, probe: Probe): Either[String, Probe] = Right(keep(probe))

  test("producing returns the body's wrapped result without releasing the kept value"):
    val probe = Probe()
    val result = Cleanup.producing[Probe, Either[String, Probe]](_.releases += 1)(wrapKept(_, probe))
    assertEquals(result, Right(probe))
    assertEquals(probe.releases, 0)

  test("producing releases a kept value when the body throws after keeping it"):
    val probe = Probe()
    val scratchFailure = IllegalStateException("scratch release failed")
    val thrown = intercept[IllegalStateException]:
      Cleanup.producing[Probe, Either[String, Probe]](_.releases += 1): keep =>
        wrapKept(keep, probe)
        throw scratchFailure
    assert(thrown eq scratchFailure)
    assertEquals(probe.releases, 1)

  test("producing propagates the failure unchanged when nothing was kept"):
    val bodyFailure = IllegalArgumentException("bad input")
    var releases = 0
    val thrown = intercept[IllegalArgumentException]:
      Cleanup.producing[Probe, Either[String, Probe]](_ => releases += 1)(_ => throw bodyFailure)
    assert(thrown eq bodyFailure)
    assertEquals(releases, 0)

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

  test("releasingUnlessRight releases once and returns a Left"):
    val releases = CountingRelease[Unit]()
    assertEquals(Cleanup.releasingUnlessRight(releases.release(()))(Left("no")), Left("no"))
    assertEquals(releases.count, 1)

  test("releasingUnlessRight releases once and rethrows the same failure"):
    val releases = CountingRelease[Unit]()
    val bodyFailure = IllegalStateException("body failed")
    val thrown = intercept[IllegalStateException]:
      Cleanup.releasingUnlessRight[String, Int](releases.release(()))(throw bodyFailure)
    assert(thrown eq bodyFailure)
    assertEquals(releases.count, 1)

  test("releasingAfter propagates a release failure after a successful body"):
    val releaseFailure = IllegalStateException("release failed")
    val thrown = intercept[IllegalStateException](Cleanup.releasingAfter(throw releaseFailure)(1))
    assert(thrown eq releaseFailure)

  test("releasingAfter keeps the body's failure and suppresses the release failure on it"):
    val bodyFailure = IllegalArgumentException("body failed")
    val releaseFailure = IllegalStateException("release failed")
    val thrown = intercept[IllegalArgumentException]:
      Cleanup.releasingAfter(throw releaseFailure)(throw bodyFailure)
    assert(thrown eq bodyFailure)
    assertEquals(thrown.getSuppressed.toSeq, Seq(releaseFailure))

  test("releasingEachAfter evaluates its items after the body"):
    val filled = scala.collection.mutable.ListBuffer.empty[String]
    val released = scala.collection.mutable.ListBuffer.empty[String]
    Cleanup.releasingEachAfter(filled.toList)(released += _)(filled += "a" += "b")
    assertEquals(released.toList, List("a", "b"))

  test("releasingEachAfter releases every item when the first release throws"):
    val releaseFailure = IllegalStateException("first release failed")
    val released = scala.collection.mutable.ListBuffer.empty[String]
    def release(item: String): Unit =
      released += item
      if item == "a" then throw releaseFailure
    val thrown =
      intercept[IllegalStateException](Cleanup.releasingEachAfter(List("a", "b", "c"))(release)(()))
    assert(thrown eq releaseFailure)
    assertEquals(released.toList, List("a", "b", "c"))
