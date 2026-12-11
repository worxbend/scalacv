package scalacv

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** `-Dscalacv.trackOwnership=true` is read once, when [[Managed]] loads, so this suite's own JVM (which runs
  * without it) cannot observe it: a child JVM started with the flag runs [[TrackOwnershipProbe]] instead.
  */
class TrackOwnershipTest extends munit.FunSuite:

  test("with trackOwnership on, reusing a spent Image carries the consuming call as its cause"):
    val output = Files.createTempFile("scalacv-track-ownership", ".log")
    val process = new ProcessBuilder(
      ChildJvm.javaExecutable,
      "-Dscalacv.trackOwnership=true",
      "-cp",
      ChildJvm.classpathEntries(getClass.getClassLoader).mkString(File.pathSeparator),
      "scalacv.TrackOwnershipProbe"
    ).redirectErrorStream(true).redirectOutput(output.toFile).start()
    try
      assert(process.waitFor(20, TimeUnit.SECONDS), "the probe JVM timed out")
      val log = Files.readString(output)
      assertEquals(process.exitValue(), 0, log)
      assertEquals(
        log.linesIterator.filter(line => line.startsWith("cause=") || line.startsWith("hint=")).toList,
        List("cause=this handle was consumed here", "hint=false")
      )
    finally
      if process.isAlive then
        process.destroyForcibly()
        process.waitFor(10, TimeUnit.SECONDS): Unit
      Files.deleteIfExists(output): Unit

object TrackOwnershipProbe:
  def main(args: Array[String]): Unit =
    OpenCv.load()
    val image = Image.blank(4, 4)
    image.gray.close()
    try
      image.width: Unit
      throw AssertionError("a spent Image must not answer a query")
    catch
      case error: IllegalStateException =>
        println("cause=" + Option(error.getCause).map(_.getMessage).getOrElse("null"))
        // The flag is already on, so the message must not tell the caller to turn it on.
        println("hint=" + error.getMessage.contains("scalacv.trackOwnership"))
