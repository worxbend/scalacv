package scalacv.bench

import org.opencv.core.Core

import scalacv.{Managed, OpenCv, PixelHash}

/** The harness's statistics and bookkeeping: every published benchmark number is only as honest as these. */
class BenchTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private val Tolerance = 1e-9

  test("fromSamples: mean and sample (n - 1) standard deviation"):
    val result = Bench.Result.fromSamples("known", Array(2L, 4L, 4L, 4L, 5L, 5L, 7L, 9L))
    assertEqualsDouble(result.meanNs, 5.0, Tolerance)
    assertEqualsDouble(result.stdDevNs, math.sqrt(32.0 / 7.0), Tolerance)
    assertEquals(result.n, 8)

  test("fromSamples rejects a single sample"):
    val _ = intercept[IllegalArgumentException](Bench.Result.fromSamples("one", Array(1L)))

  test("measure rejects fewer than two iterations and a negative warmup"):
    val _ = intercept[IllegalArgumentException](Bench.measure("one", warmup = 0, iterations = 1)(()))
    val _ = intercept[IllegalArgumentException](Bench.measure("negative", warmup = -1, iterations = 2)(()))

  test("cvPercent is 0 when the mean is 0"):
    assertEqualsDouble(Bench.Result("flat", meanNs = 0.0, stdDevNs = 5.0, n = 10).cvPercent, 0.0, Tolerance)

  test("iterationsFor picks the tier at each width boundary"):
    def tier(width: Int) = Bench.iterationsFor(width, uhd = 1, fhd = 2, vga = 3)
    assertEquals(Seq(1919, 1920, 3839, 3840).map(tier), Seq(3, 2, 2, 1))

  test("measure runs the body warmup + iterations times"):
    var calls = 0
    val result = Bench.measure("count", warmup = 3, iterations = 7)(calls += 1)
    assertEquals(calls, 10)
    assertEquals(result.n, 7)

  test("restoringNativeThreads restores the thread count after a throwing body and rethrows"):
    val before = Core.getNumThreads()
    val boom = intercept[IllegalStateException]:
      Bench.restoringNativeThreads:
        Core.setNumThreads(if before == 1 then 2 else 1)
        throw IllegalStateException("boom")
    assertEquals(boom.getMessage, "boom")
    assertEquals(Core.getNumThreads(), before)

  test("BenchImages.scene is deterministic"):
    def hash = Managed.use(BenchImages.scene(640, 480))(PixelHash.of)
    assertEquals(hash, hash)
