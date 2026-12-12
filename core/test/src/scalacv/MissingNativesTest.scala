package scalacv

import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.nio.file.Path

import scala.util.Using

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

  test(
    "loading OpenCv in a second classloader fails with another-classloader guidance and leaves isLoaded false"
  ):
    val probe = ChildJvm.run(
      "scalacv.AnotherClassloaderProbe",
      Seq.empty,
      ChildJvm.classpathEntries(getClass.getClassLoader)
    )
    assertEquals(probe.exitCode, 0, probe.log)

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

object AnotherClassloaderProbe:
  def main(args: Array[String]): Unit =
    OpenCv.load()
    require(OpenCv.isLoaded, "first classloader must mark natives as loaded")
    val urls = System
      .getProperty("java.class.path")
      .split(File.pathSeparator)
      .filter(_.nonEmpty)
      .map(entry => Path.of(entry).toUri.toURL)
    Using.resource(new URLClassLoader(urls, ClassLoader.getPlatformClassLoader)): secondLoader =>
      val openCvClass = Class.forName("scalacv.OpenCv", true, secondLoader)
      val loadMethod = openCvClass.getMethod("load")
      val isLoadedMethod = openCvClass.getMethod("isLoaded")
      try
        loadMethod.invoke(null): Unit
        throw AssertionError("loading natives in a second classloader must fail")
      catch
        case ite: InvocationTargetException =>
          val cause = Option(ite.getCause).getOrElse(ite)
          require(
            cause.getClass.getName == classOf[CvError.NativesMissing].getName,
            s"expected CvError.NativesMissing, got ${cause.getClass.getName}: $cause"
          )
          require(
            Option(cause.getMessage).exists(_.contains("another classloader")),
            s"missing another-classloader guidance: ${cause.getMessage}"
          )
          val secondLoaded = isLoadedMethod.invoke(null).asInstanceOf[Boolean]
          require(!secondLoaded, "second classloader must keep isLoaded == false after failure")
