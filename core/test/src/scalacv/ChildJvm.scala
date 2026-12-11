package scalacv

import java.io.File
import java.net.URLClassLoader
import java.nio.file.Path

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
    def urls(current: ClassLoader): List[String] =
      if current == null then Nil
      else
        val own = current match
          case u: URLClassLoader => u.getURLs.toList.map(u => Path.of(u.toURI).toString)
          case _ => Nil
        own ::: urls(current.getParent)
    (System.getProperty("java.class.path").split(File.pathSeparator).toList ::: urls(loader)).distinct
