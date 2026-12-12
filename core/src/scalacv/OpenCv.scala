package scalacv

import java.io.{File, IOException}

import scala.annotation.tailrec
import scala.collection.mutable

import org.bytedeco.javacpp.Loader
import org.bytedeco.opencv.global.opencv_core
import org.bytedeco.opencv.opencv_java

/** Loads the OpenCV native libraries, without ever requiring a GUI toolkit.
  *
  * The obvious approach — `Loader.load(classOf[opencv_java])` — does not work on a headless machine. javacpp
  * eagerly initialises the whole preset graph, and `opencv_highgui` is GTK2-linked on Linux, so on a box
  * without GTK it throws and takes `objdetect`, `calib3d`, `features2d` and `video` down with it. `objdetect`
  * is precisely what this library needs most.
  *
  * `libopencv_java` itself links no GUI toolkit. So we bring javacpp up through a GUI-free preset, extract
  * the platform payload, and then load the JNI shim, resolving its dependencies **on demand** — see `satisfy`
  * for why loading them speculatively is not merely wasteful but unsafe. The result needs no
  * `apt-get install libgtk2.0-0t64` on any runner.
  */
object OpenCv:

  private val JniName = "opencv_java"

  private val LinuxMissing = raw"([\w.+-]+\.so[\w.]*): cannot open shared object file".r
  private val MacMissing = raw"Library not loaded: (?:@rpath/)?([\w.+-]+\.dylib)".r
  private val NativeLibSuffix = raw".*\.(so|dylib|dll)(\.\d+)*".r

  @volatile private var loaded = false

  /** Loads the natives. Idempotent and safe to call from several threads.
    *
    * A failed load is not remembered: the next call tries again from the start, so a caller that fixes the
    * cause (adds the native jars to a child classloader, frees disk space for the javacpp cache) can retry.
    *
    * @throws CvError.NativesMissing
    *   if the natives cannot be extracted into the javacpp cache, or the JNI shim or one of its dependencies
    *   cannot be loaded.
    */
  def load(): Unit =
    if !loaded then
      synchronized:
        if !loaded then
          doLoad()
          loaded = true

  /** True once [[OpenCv.load]] has completed successfully. */
  def isLoaded: Boolean = loaded

  private def doLoad(): Unit =
    try
      Loader.load(classOf[opencv_core])
      val platform = Loader.getPlatform
      val (jni, payload) = extractPayload(platform)
      jni match
        case Some(f) => satisfy(f, payload)
        case None =>
          throw CvError.NativesMissing(
            s"no $JniName library in the extracted $platform payload"
          )
    catch
      case e: CvError => throw e
      case interrupted: Interrupts.InterruptedIo =>
        Interrupts.rethrow(interrupted)
      case e: IOException =>
        throw CvError.NativesMissing(
          s"could not extract the OpenCV natives for $platformOrUnknown into the javacpp cache: " +
            s"${Causes.describe(e)}. Check that ~/.javacpp (or -Dorg.bytedeco.javacpp.cachedir) is writable.",
          e
        )
      case e: (UnsatisfiedLinkError | NoClassDefFoundError) =>
        throw CvError.NativesMissing(nativesMissingHelp(e.getMessage), e)

  private def extractPayload(platform: String): (Option[File], Map[String, File]) =
    val extracted =
      Loader.cacheResources(classOf[opencv_java], s"/org/bytedeco/opencv/$platform/")
    // Each extracted entry anchors its own containment root, so a library is kept only if it really
    // lives inside the directory javacpp extracted it to — see [[withinRoot]].
    val all = extracted.iterator
      .flatMap(e => collectLibs(if e.isDirectory then e else e.getParentFile, e))
      .toVector
    val (jni, modules) = all.partition(_.getName.contains(JniName))
    (jni.headOption, modules.map(f => f.getName -> f).toMap)

  /** Loads `target`, resolving its dependencies **on demand** from the extracted payload.
    *
    * The obvious approach — `dlopen(RTLD_GLOBAL)` every module library and let a retry loop sort out the
    * order — is actively dangerous, and it took a JVM crash to find out why. The bundled
    * `libopencv_highgui.so` carries *unversioned* `NEEDED` entries (`libopencv_core.so`, not
    * `libopencv_core.so.413`). Loading it makes the dynamic linker search the system path, and on a machine
    * that happens to have OpenCV installed it does not fail — it succeeds, mapping six `libopencv_*.so.5.0.0`
    * system libraries into the global namespace, where they interpose on our 4.13.0 symbols. The next call
    * that crosses between the two ABIs dies in `cv::Mat::release()` with no Java stack trace. Reproduced
    * exactly that way.
    *
    * So on Linux and macOS: never speculatively load a library. Try the JNI shim, read the soname out of the
    * `UnsatisfiedLinkError`, load *that* library from the payload, and try again. The shim asks only for what
    * it actually needs, which on Linux excludes highgui entirely and on macOS includes it — correct on both
    * without a platform conditional. And a dependency we cannot satisfy from the payload is a real error
    * rather than something the linker quietly resolves against whatever the host has lying around.
    *
    * Windows is the exception. Its `UnsatisfiedLinkError` is `Can't find dependent libraries` and names no
    * library, so the soname cannot be extracted and demand-driven loading has nothing to act on. There a bulk
    * retry-load is used instead — and it is *safe* there for the reason it is not on Linux: the Windows DLL
    * names embed the version (`opencv_core4130.dll`, not `opencv_core.dll`), so a bulk load cannot silently
    * bind a different major version's DLL from the system, and `opencv_highgui` links only the OS-provided
    * USER32/GDI32, which are always present. The bulk fallback is gated on the platform for exactly that
    * reason — see [[bulkLoadIsSafe]] — because "the message named no library" is *not* a Windows-only
    * condition: a cross-classloader conflict, an undefined symbol, a `noexec` cache mount or an architecture
    * mismatch all produce messages [[missingSoname]] cannot parse, on every platform.
    *
    * Throws the `UnsatisfiedLinkError` or a [[CvError.NativesMissing]] describing the first dependency it
    * cannot satisfy; off Windows an unparseable error is rethrown as-is rather than bulk-loaded around.
    */
  private def satisfy(target: File, payload: Map[String, File]): Unit =
    // Named for what it holds — the dependency files already loaded on this path — rather than `loaded`,
    // which is the object's own load-completion flag a few lines up. Two different things under one name in
    // one file is a trap for the next reader even though the scopes never actually collide.
    val dependenciesLoaded = mutable.Set.empty[String]

    // `lastMissing` is threaded per retry chain, not shared: satisfying a dependency on one path cannot mask
    // a genuine repeat on another.
    def loadWithSonameRetry(load: () => Unit, what: String, lastMissing: String): Unit =
      try load()
      catch
        case e: UnsatisfiedLinkError =>
          missingSoname(e.getMessage) match
            case Some(missing) =>
              resolveDependency(missing, what, lastMissing, e)
              loadWithSonameRetry(load, what, missing)
            case None => throw e

    def resolveDependency(missing: String, what: String, lastMissing: String, e: UnsatisfiedLinkError): Unit =
      if missing == lastMissing then
        // Asking for the same library twice means loading it did not help.
        throw CvError.NativesMissing(
          s"$what needs $missing, which is in the payload but does not satisfy it",
          e
        )
      val dep = payloadDependency(payload, missing, what, e)
      if !dependenciesLoaded.add(dep.getName) then
        throw CvError.NativesMissing(
          s"$what needs $missing, which was already loaded from the payload (${dep.getName}) but does not satisfy it",
          e
        )
      // Load the dependency on its own fresh path, then retry the original load — remembering this round's
      // missing soname, so a repeat of it means loading the dependency did not help.
      loadWithFallback(() => Loader.loadGlobal(dep.getAbsolutePath), dep.getName)

    def withWindowsBulkFallback(load: () => Unit): Unit =
      try load()
      catch
        // The error named no library. Only Windows reaches here legitimately, and only there is a bulk load
        // safe; everywhere else an unparseable message means the shim failed for a reason no amount of extra
        // loading can fix (already loaded in another classloader, undefined symbol, noexec mount, wrong ELF
        // class), and sweeping the payload with RTLD_GLOBAL would map a system OpenCV of a different major
        // version over ours — the crash described above. So off Windows the original error is rethrown
        // untouched.
        case _: UnsatisfiedLinkError if bulkLoadIsSafe(Loader.getPlatform) =>
          bulkLoad(payload.values)
          load()

    def loadWithFallback(load: () => Unit, what: String): Unit =
      withWindowsBulkFallback(() => loadWithSonameRetry(load, what, ""))

    loadWithFallback(() => System.load(target.getAbsolutePath), target.getName)

  /** The payload file for the `missing` soname. Absent from the payload, it throws [[CvError.NativesMissing]]
    * for `what` with `cause` attached.
    */
  private def payloadDependency(
      payload: Map[String, File],
      missing: String,
      what: String,
      cause: UnsatisfiedLinkError
  ): File =
    payload
      .get(missing)
      .getOrElse:
        throw CvError.NativesMissing(
          s"""$what needs $missing, which is not in the extracted OpenCV payload.
           |
           |This is a dependency of OpenCV itself rather than of scalacv. It usually means
           |the platform-classifier jar is incomplete or was extracted only partially; try
           |clearing the javacpp cache (~/.javacpp) and running again.""".stripMargin,
          cause
        )

  /** Whether the speculative bulk load is safe on `platform`, which is a javacpp platform string such as
    * `linux-x86_64`, `macosx-arm64` or `windows-x86_64`.
    *
    * Windows only. Its DLL names embed the major version (`opencv_core4130.dll`), so `LoadLibrary` cannot
    * silently bind a system OpenCV of a different major version; the ELF and Mach-O payloads ship
    * *unversioned* names (`libopencv_core.so`) that the dynamic linker will happily resolve against whatever
    * the host has installed, which is the ABI-mixing crash `satisfy` describes.
    *
    * Fails closed: an absent or unrecognised platform string means "not safe", because the cost of wrongly
    * declining is a clear error and the cost of wrongly allowing is a SIGSEGV with no Java stack trace.
    */
  private[scalacv] def bulkLoadIsSafe(platform: String | Null): Boolean =
    Option(platform).exists(_.startsWith("windows"))

  /** Loads every library in `libs`, retrying until a whole pass makes no progress.
    *
    * Only used on Windows — [[bulkLoadIsSafe]] is the gate — where the linker error is uninformative. An
    * [[UnsatisfiedLinkError]] is tolerated: link order is a DAG we do not know, so a library that fails on
    * one pass may succeed on the next once its dependencies are in, and `highgui` failing is not fatal.
    * Interruption and every other failure propagate. An interrupt restores the flag before it is rethrown, so
    * cancellation is not reported later as a missing native library.
    */
  private def bulkLoad(libs: Iterable[File]): Unit =
    @tailrec def pass(remaining: List[File]): Unit =
      if remaining.nonEmpty then
        val stillMissing = remaining.filter: f =>
          try
            Loader.loadGlobal(f.getAbsolutePath)
            false
          catch case thrown: Throwable => keepForLinkRetry(thrown)
        if stillMissing.size < remaining.size then pass(stillMissing)
    pass(libs.toList)

  /** `true` only for a missing dependency, which a later pass may satisfy. Everything else is rethrown. */
  private[scalacv] def keepForLinkRetry(thrown: Throwable): Boolean =
    thrown match
      case _: UnsatisfiedLinkError => true
      case interrupted: InterruptedException => Interrupts.rethrow(interrupted)
      case other => throw other

  /** Pulls the missing library's name out of a linker error, on any of the three platforms.
    *
    *   - Linux: `libopencv_xphoto.so.413: cannot open shared object file: No such file or directory`
    *   - macOS: `Library not loaded: @rpath/libopencv_highgui.413.dylib`
    *   - Windows: `Can't find dependent libraries` — no name, so this returns None and `satisfy` falls back
    *     to a bulk load (safe there; see its comment).
    *
    * `None` does not mean "Windows". Any message this cannot parse yields it, including several that only
    * ever occur on Linux or macOS, which is why `satisfy` gates the bulk fallback on [[bulkLoadIsSafe]]
    * rather than on this returning `None`.
    */
  private[scalacv] def missingSoname(message: String | Null): Option[String] =
    Option(message).flatMap: m =>
      LinuxMissing.findFirstMatchIn(m).map(_.group(1)).orElse(MacMissing.findFirstMatchIn(m).map(_.group(1)))

  /** javacpp hands back a mix of files and directories depending on the resource layout. `root` is the
    * directory the walk started in; libraries and subdirectories that escape it are dropped — see
    * [[withinRoot]] — and canonical directory paths are tracked so a symlink cycle cannot overflow the stack.
    */
  private[scalacv] def collectLibs(root: File | Null, f: File): Seq[File] =
    val rootCanonical = Option(root).flatMap(canonicalPathOf)
    def isAllowedDir(canon: String): Boolean =
      root == null || rootCanonical.exists(rc => rc == canon || isPathWithin(rc, canon))
    def isAllowedFile(entry: File): Boolean =
      isNativeLib(entry.getName) && (root == null || rootCanonical.exists(withinRootCanonical(_, entry)))
    def walk(entry: File, visited: Set[String]): Seq[File] =
      if entry.isDirectory then
        canonicalPathOf(entry) match
          case Some(canon) if !visited.contains(canon) && isAllowedDir(canon) =>
            val nextVisited = visited + canon
            Option(entry.listFiles).toSeq.flatten.flatMap(walk(_, nextVisited))
          case _ => Seq.empty
      else if isAllowedFile(entry) then Seq(entry)
      else Seq.empty
    walk(f, Set.empty)

  private def canonicalPathOf(f: File): Option[String] =
    try Some(f.getCanonicalPath)
    catch
      case interrupted: Interrupts.InterruptedIo => Interrupts.rethrow(interrupted)
      case _: IOException => None

  private def isPathWithin(rootPath: String, filePath: String): Boolean =
    val prefix = if rootPath.endsWith(File.separator) then rootPath else rootPath + File.separator
    filePath.startsWith(prefix)

  private def withinRootCanonical(rootPath: String, f: File): Boolean =
    canonicalPathOf(f).exists(isPathWithin(rootPath, _))

  /** Whether `f` really lives under `root`, with symlinks resolved.
    *
    * The extracted payload is not all regular files. javacpp materialises the unversioned aliases as
    * symlinks, and on a machine with OpenCV already installed one of them can point straight out of the
    * cache: on the machine this was found on, `libopencv_highgui.so` → `/usr/lib/libopencv_highgui.so.5.0.0`
    * — whose own `NEEDED` entries name OpenCV **5.x** core, imgproc and imgcodecs. Handing that path to the
    * dynamic linker is the ABI-mixing crash `satisfy` describes, so an entry that escapes the directory
    * javacpp extracted never enters the payload map in the first place. Defence in depth behind
    * [[bulkLoadIsSafe]]: the demand-driven path only ever looks up versioned sonames, which these aliases are
    * not, but nothing in the types says it must stay that way.
    *
    * A `null` root (an extracted entry sitting at the filesystem root) cannot be judged, so it is allowed; a
    * path that cannot be canonicalised at all is dropped, because a library the filesystem will not resolve
    * is not one worth loading. An interrupt during canonicalisation is not that case: it is rethrown with the
    * flag restored, so [[collectLibs]] cannot report cancellation as a missing native library.
    */
  private[scalacv] def withinRoot(root: File | Null, f: File): Boolean =
    root match
      case null => true
      case r => canonicalPathOf(r).exists(withinRootCanonical(_, f))

  /** The library-name prefix comes from javacpp rather than being hardcoded, because Windows has none: module
    * libraries are `libopencv_core.so.413` on Linux, `libopencv_core.413.dylib` on macOS and
    * `opencv_core4130.dll` on Windows. Names are version-suffixed, so the extension test cannot be
    * `endsWith`. And the payload also ships `cv2.cpython-*.so`, a Python extension module that is not
    * loadable as a plain shared library — hence matching on the `opencv_` prefix rather than on the suffix
    * alone.
    */
  private lazy val libPrefix: String =
    Option(Loader.loadProperties().getProperty("platform.library.prefix")).getOrElse("")

  private[scalacv] def isNativeLib(n: String): Boolean =
    n.startsWith(s"${libPrefix}opencv_") && NativeLibSuffix.matches(n)

  /** The natives are not on the classpath — which, for a consumer, is the expected state until they add the
    * dependency for their platform. Tell them exactly what to add, for the platform they are actually on,
    * rather than making them find it.
    *
    * One failure wears this exception's clothes without being this failure: a JVM refuses to map the same
    * native file twice, so a second classloader loading scalacv throws `UnsatisfiedLinkError: … already
    * loaded in another classloader` even though the jars are right there. Advising that user to add
    * dependencies they demonstrably already have sends them down a dead end, so that message gets its own
    * text.
    */
  private def nativesMissingHelp(cause: String | Null): String =
    if Option(cause).exists(_.contains("already loaded in another classloader")) then
      s"""The OpenCV natives are on the classpath but another classloader in this JVM has already
         |loaded them ($cause).
         |
         |A JVM maps a given native library file into exactly one classloader, so the second one to
         |ask gets this error. Loading a second copy is not an option either: two copies of
         |libopencv_java each keep their own globals, and a Mat allocated by one is meaningless to the
         |other. Load scalacv from a classloader both sides share — in a servlet container that means
         |the container's shared/common library directory rather than each web application's
         |WEB-INF/lib; in OSGi, a single bundle that exports scalacv rather than one copy per
         |bundle.""".stripMargin
    else nativesNotOnClasspathHelp(cause)

  private def platformOrUnknown: String =
    try Loader.getPlatform
    catch case _: (RuntimeException | LinkageError) => "<your-platform>"

  /** The genuine "add the dependency" case, split out so the classloader message above reads as prose. */
  private def nativesNotOnClasspathHelp(cause: String | Null): String =
    val plat = platformOrUnknown
    // The versions come from Build, which is generated from the build's own Deps block: a hard-coded
    // number here would keep telling users to add whatever release was current when this text was
    // written, which for a "your classpath is wrong" message is the one thing it must not do.
    s"""OpenCV natives are not on the classpath ($cause).
       |
       |scalacv depends on the classifier-less OpenCV Java API only, because a build tool cannot
       |express a per-platform classifier in a published POM. Add the natives for your platform:
       |
       |  "org.bytedeco" % "opencv"   % "${Build.openCvArtifactVersion}" classifier "$plat"
       |  "org.bytedeco" % "openblas" % "${Build.openBlasArtifactVersion}" classifier "$plat"
       |
       |Both lines are needed: libopencv_core links libopenblas. If you would rather not pick a
       |platform, "org.bytedeco" % "opencv-platform" % "${Build.openCvArtifactVersion}" bundles every
       |one, at a cost of about 408 MB.""".stripMargin
