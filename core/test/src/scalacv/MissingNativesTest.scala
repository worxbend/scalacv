package scalacv

class MissingNativesTest extends munit.FunSuite:

  test("missing natives retain dependency guidance on initial load and retry"):
    val classpath = ChildJvm
      .classpathEntries(getClass.getClassLoader)
      .filterNot(_.matches(".*-(linux|macosx|windows|android|ios)-[^/]+\\.jar"))
    val probe = ChildJvm.run(
      "scalacv.MissingNativesProbe",
      Seq("-Dorg.bytedeco.javacpp.platform=missing-natives"),
      classpath
    )
    assertEquals(probe.exitCode, 0, probe.log)
    assertEquals(
      probe.log.linesIterator.filter(_.startsWith("cause=")).toList,
      List("cause=UnsatisfiedLinkError", "cause=NoClassDefFoundError")
    )

object MissingNativesProbe:
  def main(args: Array[String]): Unit =
    for _ <- 1 to 2 do
      try
        OpenCv.load()
        throw AssertionError("loading without native jars must fail")
      catch
        case error: CvError.NativesMissing =>
          require(!OpenCv.isLoaded, "failed loading must not mark natives as loaded")
          require(error.getMessage.contains(Build.openCvArtifactVersion), error.getMessage)
          require(error.getMessage.contains(Build.openBlasArtifactVersion), error.getMessage)
          println("cause=" + Option(error.getCause).map(_.getClass.getSimpleName).getOrElse("null"))
