package scalacv.vision

/** The rollback guard for owned results that escape nested scratch scopes. */
class ProducingTest extends munit.FunSuite:

  private final class Probe extends AutoCloseable:
    var closes = 0
    override def close(): Unit = closes += 1

  test("a successful body returns its kept result without closing it"):
    val probe = Probe()
    val result = Producing[Probe](keep => keep(probe))
    assert(result eq probe)
    assertEquals(probe.closes, 0)

  test("a throw after the result was kept closes it and propagates the original failure"):
    val probe = Probe()
    val scratchFailure = IllegalStateException("scratch release failed")
    val thrown = intercept[IllegalStateException]:
      Producing[Probe]: keep =>
        keep(probe)
        throw scratchFailure
    assert(thrown eq scratchFailure)
    assertEquals(probe.closes, 1)

  test("a close failure during rollback is suppressed on the rethrown body failure"):
    val closeFailure = IllegalStateException("close failed")
    val failingProbe = new AutoCloseable:
      override def close(): Unit = throw closeFailure
    val bodyFailure = IllegalArgumentException("body failed")
    val thrown = intercept[IllegalArgumentException]:
      Producing[AutoCloseable]: keep =>
        keep(failingProbe)
        throw bodyFailure
    assert(thrown eq bodyFailure)
    assertEquals(thrown.getSuppressed.toSeq, Seq[Throwable](closeFailure))

  test("a throw before anything was kept propagates unchanged"):
    val bodyFailure = IllegalArgumentException("bad input")
    val thrown = intercept[IllegalArgumentException]:
      Producing[Probe](_ => throw bodyFailure)
    assert(thrown eq bodyFailure)
