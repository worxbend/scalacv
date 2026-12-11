package scalacv

/** [[Cleanup.producing]]: the rollback guard for an owned value that a body wraps before returning. */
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
