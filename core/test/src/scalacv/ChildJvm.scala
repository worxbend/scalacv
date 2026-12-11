package scalacv

import java.io.File
import java.net.URLClassLoader
import java.nio.file.{Files, Path}
import java.util.concurrent.TimeUnit

import scala.concurrent.duration.*

/** What a suite needs to start a probe `main` in a fresh JVM: a system property such as
  * `scalacv.trackOwnership`, or a missing native jar, is read once per JVM, so its effect can only be
  * observed in a child process.
  */
object ChildJvm:

  /** The `java` executable of the running JVM. */
  def javaExecutable: String = Path.of(System.getProperty("java.home"), "bin", "java").toString

  /** Every classpath entry visible to `loader`: `java.class.path` first, then each `URLClassLoader` up the
    * parent chain, since a test runner may load the suite through its own loader. Duplicates are dropped.
    */
  def classpathEntries(loader: ClassLoader): List[String] =
    val loaderChain = Iterator.unfold(Option(loader))(_.map(current => (current, Option(current.getParent))))
    val loaderUrls = loaderChain.flatMap {
      case u: URLClassLoader => u.getURLs.iterator.map(url => Path.of(url.toURI).toString)
      case _ => Iterator.empty
    }.toList
    (System.getProperty("java.class.path").split(File.pathSeparator).toList ::: loaderUrls).distinct

  /** What a finished probe JVM left behind: its exit code and its combined stdout and stderr. */
  final case class ProbeRun(exitCode: Int, log: String)

  /** Runs `mainClass` in a child JVM and waits for it to finish.
    *
    * Stdout and stderr go to one temp log, read back into the result and then deleted. A probe still running
    * after `timeout` fails the calling test with whatever it logged; it is killed either way, so no child JVM
    * outlives the suite.
    */
  def run(
      mainClass: String,
      jvmArgs: Seq[String],
      classpath: Seq[String],
      timeout: FiniteDuration = 20.seconds
  ): ProbeRun =
    TempDirs.withTempFile("scalacv-probe-", ".log"): logFile =>
      val command =
        (javaExecutable +: jvmArgs) ++ Seq("-cp", classpath.mkString(File.pathSeparator), mainClass)
      val process =
        new ProcessBuilder(command*).redirectErrorStream(true).redirectOutput(logFile.toFile).start()
      try
        if !process.waitFor(timeout.toMillis, TimeUnit.MILLISECONDS) then
          throw AssertionError(s"$mainClass did not finish within $timeout:\n${Files.readString(logFile)}")
        ProbeRun(process.exitValue(), Files.readString(logFile))
      finally
        if process.isAlive then
          process.destroyForcibly()
          process.waitFor(ProbeKillWaitSeconds, TimeUnit.SECONDS): Unit

  private val ProbeKillWaitSeconds = 10L
