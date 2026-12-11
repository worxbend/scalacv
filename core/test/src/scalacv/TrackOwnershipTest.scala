package scalacv

/** `-Dscalacv.trackOwnership=true` is read once, when [[Managed]] loads, so this suite's own JVM (which runs
  * without it) cannot observe it: a child JVM started with the flag runs [[TrackOwnershipProbe]] instead.
  */
class TrackOwnershipTest extends munit.FunSuite:

  test("with trackOwnership on, reusing a spent Image carries the consuming call as its cause"):
    val probe = ChildJvm.run(
      "scalacv.TrackOwnershipProbe",
      Seq("-Dscalacv.trackOwnership=true"),
      ChildJvm.classpathEntries(getClass.getClassLoader)
    )
    assertEquals(probe.exitCode, 0, probe.log)
    assertEquals(
      probe.log.linesIterator.filter(line => line.startsWith("cause=") || line.startsWith("hint=")).toList,
      List("cause=this handle was consumed here", "hint=false")
    )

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
