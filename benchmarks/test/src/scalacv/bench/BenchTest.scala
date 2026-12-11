package scalacv.bench

import org.opencv.core.{Core, CvType}

import scalacv.{Managed, OpenCv, PixelHash}

/** The harness's statistics and bookkeeping: every published benchmark number is only as honest as these. */
class BenchTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private val Tolerance = 1e-9

  /** A native thread count different from the current one, so setting it is an observable change. */
  private def otherThreadCount(current: Int): Int = if current == 1 then 2 else 1

  /** Whether this OpenCV build honours `setNumThreads(target)`: one built without a parallel backend keeps
    * reporting its own count, and a test of the restore logic would then pass without exercising it.
    */
  private def threadCountSettable(target: Int): Boolean =
    Bench.restoringNativeThreads:
      Core.setNumThreads(target)
      Core.getNumThreads() == target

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

  test("reductionPercentFrom is positive when faster and negative when slower"):
    val baseline = Bench.Result("baseline", meanNs = 200.0, stdDevNs = 0.0, n = 10)
    assertEqualsDouble(Bench.Result("fast", 150.0, 0.0, 10).reductionPercentFrom(baseline), 25.0, Tolerance)
    assertEqualsDouble(Bench.Result("slow", 300.0, 0.0, 10).reductionPercentFrom(baseline), -50.0, Tolerance)

  test("distinguishableFrom is true only when the 95% intervals do not overlap, in either direction"):
    // stdDevNs = 10 / 1.96 with n = 1 makes each half-width exactly 10 ns.
    def result(meanNs: Double) = Bench.Result(s"mean=$meanNs", meanNs, stdDevNs = 10.0 / 1.96, n = 1)
    val base = result(100.0)
    assert(result(121.0).distinguishableFrom(base), "faster by more than both half-widths")
    assert(result(79.0).distinguishableFrom(base), "slower by more than both half-widths")
    assert(!result(120.0).distinguishableFrom(base), "touching intervals overlap")
    assert(!result(105.0).distinguishableFrom(base), "overlapping intervals")
    assert(result(121.0).distinguishableFrom(base) == base.distinguishableFrom(result(121.0)), "symmetric")

  test("consume folds the output's row count into the sink and releases the Mat"):
    val mat = BenchImages.filled(3, 4, CvType.CV_8UC1)
    val before = Bench.sink
    Bench.consume(Managed(mat))
    assertEquals(Bench.sink ^ before, 4L)
    assert(mat.empty(), "consume must release the Mat it consumed")

  test("FrameIterations.at picks the tier at each width boundary"):
    val counts = Bench.FrameIterations(uhd = 1, fhd = 2, vga = 3)
    assertEquals(Seq(1919, 1920, 3839, 3840).map(counts.at), Seq(3, 2, 2, 1))

  test("measureFrame times the tier's count after a third as many warmup calls"):
    var calls = 0
    val result =
      Bench.measureFrame("frame", BenchImages.Vga.width, Bench.FrameIterations(1, 2, 9))(calls += 1)
    assertEquals((calls, result.n), (12, 9))

  test("requireIdentical passes on equal hashes and names both outputs and the frame when they differ"):
    Bench.requireIdentical("640x480", "chain" -> 7L, "reuse" -> 7L)
    val failure = intercept[IllegalArgumentException]:
      Bench.requireIdentical("640x480", "chain" -> 7L, "reuse" -> 8L)
    assert(failure.getMessage.contains("chain and reuse outputs differ at 640x480"), failure.getMessage)

  test("measure runs the body warmup + iterations times"):
    var calls = 0
    val result = Bench.measure("count", warmup = 3, iterations = 7)(calls += 1)
    assertEquals(calls, 10)
    assertEquals(result.n, 7)

  test("restoringNativeThreads restores the thread count after a throwing body and rethrows"):
    val before = Core.getNumThreads()
    val other = otherThreadCount(before)
    assume(threadCountSettable(other), s"this OpenCV build ignores setNumThreads($other)")
    val boom = intercept[IllegalStateException]:
      Bench.restoringNativeThreads:
        Core.setNumThreads(other)
        throw IllegalStateException("boom")
    assertEquals(boom.getMessage, "boom")
    assertEquals(Core.getNumThreads(), before)

  test("withNativeThreads runs the body on n native threads and restores the previous count"):
    val before = Core.getNumThreads()
    val n = otherThreadCount(before)
    assume(threadCountSettable(n), s"this OpenCV build ignores setNumThreads($n)")
    assertEquals(Bench.withNativeThreads(n)(Core.getNumThreads()), n)
    assertEquals(Core.getNumThreads(), before)

  test("BenchImages.scene at VGA matches its pinned golden hash"):
    // Pinned once from the fixture; it changes only when BenchImages.scene itself changes, and then every
    // published benchmark figure was measured on different pixels and must be re-run.
    val FrameSize(w, h) = BenchImages.Vga
    assertEquals(Managed.use(BenchImages.scene(w, h))(PixelHash.of), BenchTest.SceneVgaHash)

  test("BenchImages.filled has the requested rows, cols and type"):
    Managed.use(BenchImages.filled(64, 48, CvType.CV_16UC3)): m =>
      assertEquals((m.rows, m.cols, m.`type`), (48, 64, CvType.CV_16UC3))

  test("BenchImages.gray is single-channel 8-bit and not flat"):
    val FrameSize(w, h) = BenchImages.Vga
    Managed.use(BenchImages.gray(w, h)): g =>
      assertEquals(g.`type`, CvType.CV_8UC1)
      val range = Core.minMaxLoc(g)
      assertNotEquals(range.minVal, range.maxVal)

  test("ArenaReuseBench: chain and reuse produce identical output at VGA"):
    val FrameSize(w, h) = BenchImages.Vga
    ArenaReuseBench.verifyEquivalence(w, h)

  test("GrayBlurCloneBench: clone+blur and blur direct produce identical output at VGA"):
    val FrameSize(w, h) = BenchImages.Vga
    GrayBlurCloneBench.verifyEquivalence(w, h)

  test("FeaturesCountBench: countMatches agrees with matches(...).size at the default ORB budget"):
    FeaturesCountBench.verifyEquivalence(features = 500)

object BenchTest:

  /** PixelHash of `BenchImages.scene` at VGA. */
  private val SceneVgaHash = 8298671914696613937L
