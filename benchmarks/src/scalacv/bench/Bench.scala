package scalacv.bench

import java.lang.management.ManagementFactory
import java.util.Arrays

import scala.jdk.CollectionConverters.*

import org.opencv.core.{Core, Mat}

import scalacv.{Cleanup, Managed}

/** A small, honest micro-benchmark harness.
  *
  * Not JMH — see the `benchmarks` module scaladoc for why — but it does the things that make a timing number
  * trustworthy for the wins this repo cares about:
  *
  *   - warms the JIT to steady state before measuring, then measures many iterations;
  *   - reports the mean, the sample standard deviation and a 95% confidence half-width on the mean, so a
  *     delta can be judged against noise;
  *   - consumes every result through [[blackhole]], so the JIT cannot dead-code-eliminate the work;
  *   - prints the JVM and the GC so a pasted number is reproducible.
  *
  * The 95% CI uses a normal approximation (iteration count is large), half-width = 1.96·σ/√n. Two results are
  * "distinguishable" when their CIs do not overlap.
  */
object Bench:

  /** A sink the JIT cannot see through: every benchmark folds its result here so the computation is not
    * proved dead. `@volatile` forces the store to be observable. Public on purpose: nothing reads it, so a
    * private sink is a dead write to scalac (`-Werror` rejects it) and an easier one for the JIT to drop.
    */
  @volatile var sink: Long = 0L

  /** Consume an `Int` without boxing it — the common case (a size, a row count, a hash). */
  def blackhole(x: Int): Unit = sink ^= x.toLong

  /** Consume a `Long` without boxing it. */
  def blackhole(x: Long): Unit = sink ^= x

  /** Consume an arbitrary value so the producing work cannot be eliminated. */
  def blackhole(x: Matchable): Unit =
    val h = x match
      case null => 0L
      case n: Long => n
      case n: Int => n.toLong
      case a: Array[Byte] => Arrays.hashCode(a).toLong
      case a: Array[Int] => Arrays.hashCode(a).toLong
      case other => other.hashCode.toLong
    sink ^= h

  /** Consumes a timed run's output and frees it exactly once, so every compared shape pays the same blackhole
    * and release.
    */
  def consume(out: Managed[Mat]): Unit = out.use(m => blackhole(m.rows))

  final case class Result(name: String, meanNs: Double, stdDevNs: Double, n: Int):
    /** 95% confidence half-width on the mean (normal approximation). */
    def ci95Ns: Double = 1.96 * stdDevNs / math.sqrt(n.toDouble)
    def meanMicros: Double = meanNs / 1e3
    def ci95Micros: Double = ci95Ns / 1e3
    def cvPercent: Double = if meanNs == 0 then 0.0 else 100.0 * stdDevNs / meanNs

    /** How much faster this result is than `baseline`, as a percentage of the baseline mean: positive when
      * this one is faster, negative when it is slower.
      */
    def reductionPercentFrom(baseline: Result): Double = 100 * (1 - meanNs / baseline.meanNs)

    /** True when the two 95% confidence intervals do not overlap, in either direction. */
    def distinguishableFrom(other: Result): Boolean = math.abs(meanNs - other.meanNs) > ci95Ns + other.ci95Ns

    def render: String =
      f"$name%-38s $meanMicros%10.2f µs  ± $ci95Micros%7.2f (95%%)   cv=$cvPercent%5.1f%%  n=$n"

  object Result:
    /** The mean and sample standard deviation (n - 1 denominator) of `samples`, in nanoseconds. Needs at
      * least two samples: with fewer the n - 1 denominator makes the deviation NaN.
      */
    def fromSamples(name: String, samples: Array[Long]): Result =
      require(
        samples.length >= 2,
        s"$name: need at least 2 samples for a standard deviation, got ${samples.length}"
      )
      val n = samples.length
      val mean = samples.iterator.map(_.toDouble).sum / n
      val squaredDeviations = samples.iterator.map { sample =>
        val deviation = sample - mean
        deviation * deviation
      }.sum
      Result(name, mean, math.sqrt(squaredDeviations / (n - 1)), n)

  /** Time `body` after `warmup` untimed iterations, over `iterations` timed iterations. Each iteration is one
    * call to `body`; `body` must consume its own output via [[blackhole]].
    */
  def measure(name: String, warmup: Int = 2000, iterations: Int = 5000)(body: => Unit): Result =
    require(iterations >= 2, s"$name: need at least 2 iterations, got $iterations")
    require(warmup >= 0, s"$name: warmup must not be negative, got $warmup")
    var i = 0
    while i < warmup do { body; i += 1 }
    val samples = new Array[Long](iterations)
    i = 0
    while i < iterations do
      val t0 = System.nanoTime()
      body
      samples(i) = System.nanoTime() - t0
      i += 1
    Result.fromSamples(name, samples)

  /** Iteration counts per frame-size tier: `uhd` from the [[BenchImages.Uhd]] width up, `fhd` from the
    * [[BenchImages.FullHd]] width up, `vga` below. Big frames get fewer iterations so a run stays a few
    * seconds.
    */
  final case class FrameIterations(uhd: Int, fhd: Int, vga: Int):
    /** The count for a frame `width` wide. */
    def at(width: Int): Int =
      if width >= BenchImages.Uhd.width then uhd else if width >= BenchImages.FullHd.width then fhd else vga

  /** [[measure]] for a frame `width` wide: `counts.at(width)` timed iterations after a third as many warmup
    * ones.
    */
  def measureFrame(name: String, width: Int, counts: FrameIterations)(body: => Unit): Result =
    val iterations = counts.at(width)
    measure(name, warmup = iterations / 3, iterations = iterations)(body)

  /** Prints both labelled output hashes for the frame `label`, then requires them equal, so a timing of two
    * different computations is never reported.
    *
    * @throws IllegalArgumentException
    *   when the hashes differ.
    */
  def requireIdentical(label: String, baseline: (String, Long), candidate: (String, Long)): Unit =
    val (baselineName, baselineHash) = baseline
    val (candidateName, candidateHash) = candidate
    println(f"$label%-9s $baselineName=$baselineHash  $candidateName=$candidateHash")
    require(baselineHash == candidateHash, s"$baselineName and $candidateName outputs differ at $label")

  /** Runs `body`, then puts OpenCV's native thread count back to what it was, whatever `body` did to it. */
  def restoringNativeThreads[A](body: => A): A =
    val previous = Core.getNumThreads()
    Cleanup.releasingAfter(Core.setNumThreads(previous))(body)

  /** Runs `body` with OpenCV on `n` native threads, then restores the previous count. */
  def withNativeThreads[A](n: Int)(body: => A): A =
    restoringNativeThreads:
      Core.setNumThreads(n)
      body

  /** Header printed once per run so a pasted table is self-describing. */
  def environment: String =
    val rt = Runtime.getRuntime
    val gc = ManagementFactory.getGarbageCollectorMXBeans.asScala.map(_.getName).mkString(", ")
    val jvm = s"${sys.props("java.vm.name")} ${sys.props("java.vm.version")}"
    val os = s"${sys.props("os.name")} ${sys.props("os.arch")}"
    s"JVM: $jvm\nOS:  $os\nCPUs: ${rt.availableProcessors}   GC: $gc"

  /** Print a titled block of results. */
  def report(title: String, results: Seq[Result]): Unit =
    println(s"\n=== $title ===")
    println(environment)
    println()
    results.foreach(r => println(r.render))
    println()
