package scalacv

import scalacv.Rejects.{interceptAny, rejects}
import scalacv.TestEither.leftOrFail

/** The test helpers that fail on an unexpected success must not leak what that success handed back. */
class TestResourcesTest extends munit.FunSuite:

  private final class Probe(failure: Option[Throwable] = None) extends AutoCloseable:
    var closes = 0
    override def close(): Unit =
      closes += 1
      failure.foreach(throw _)

  test("closeIfCloseable closes a bare AutoCloseable and one wrapped in a Right or a Some"):
    val probes = Seq.fill(3)(Probe())
    TestResources.closeIfCloseable(probes(0))
    TestResources.closeIfCloseable(Right(probes(1)))
    TestResources.closeIfCloseable(Some(Right(probes(2))))
    assertEquals(probes.map(_.closes), Seq(1, 1, 1))

  test("closeIfCloseable leaves anything that holds no resource alone"):
    TestResources.closeIfCloseable(Left(Probe()))
    TestResources.closeIfCloseable(None)
    TestResources.closeIfCloseable(42)

  test("rejects closes a value the body returned instead of throwing, and still fails"):
    val probe = Probe()
    val failure = intercept[munit.FailException](rejects("refused")(Right(probe)))
    assert(failure.getMessage.contains("expected a rejection mentioning 'refused'"), failure.getMessage)
    assertEquals(probe.closes, 1)

  test("rejects suppresses a failing close onto its own failure"):
    val closeFailure = IllegalStateException("close failed")
    val probe = Probe(Some(closeFailure))
    val failure = intercept[munit.FailException](rejects("refused")(probe))
    assertEquals(failure.getSuppressed.toSeq, Seq(closeFailure))
    assertEquals(probe.closes, 1)

  test("interceptAny returns a fatal throwable that munit intercept cannot catch"):
    val fatal = new LinkageError("fatal")
    assert(interceptAny[LinkageError](throw fatal) eq fatal)

  test("interceptAny fails with the wrong throwable kept as the cause"):
    val wrong = new OutOfMemoryError("wrong")
    val failure = intercept[munit.FailException](interceptAny[LinkageError](throw wrong))
    assert(failure.getCause eq wrong, s"cause ${failure.getCause}")

  test("interceptAny closes a value the body returned instead of throwing, and still fails"):
    val probe = Probe()
    val failure = intercept[munit.FailException](interceptAny[LinkageError](Some(probe)))
    assert(failure.getMessage.contains("expected java.lang.LinkageError to be thrown"), failure.getMessage)
    assertEquals(probe.closes, 1)

  test("leftOrFail closes a Right wrapping an Option of a resource and names the expected failure"):
    val probe = Probe()
    val unexpected: Either[CvError, Option[Probe]] = Right(Some(probe))
    val failure = intercept[munit.FailException](unexpected.leftOrFail("a refusal"))
    assert(failure.getMessage.startsWith("expected a refusal, got Right("), failure.getMessage)
    assertEquals(probe.closes, 1)
