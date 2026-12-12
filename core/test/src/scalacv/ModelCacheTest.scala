package scalacv

import java.io.{File, IOException}
import java.net.{InetSocketAddress, URI}
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{AtomicMoveNotSupportedException, FileSystems, Files, Path, StandardOpenOption}
import java.security.MessageDigest
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import java.util.concurrent.{Callable, ConcurrentLinkedQueue, CountDownLatch, Executors, FutureTask, TimeUnit}
import java.util.{Locale, UUID}

import scala.jdk.CollectionConverters.*
import scala.util.Using

import com.sun.net.httpserver.{HttpExchange, HttpServer}

import scalacv.TestEither.{leftOrFail, orFail}

class ModelCacheTest extends munit.FunSuite:
  import ModelCacheTest.*

  private def withDirectory[A](body: Path => A): A = TempDirs.withTempDirectory("scalacv-model-cache-")(body)

  private def hash(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"$b%02x").mkString

  private def source(dir: Path, content: String): ModelSpec =
    val bytes = content.getBytes(UTF_8)
    val file = Files.createTempFile(dir, "source-", ".bin")
    Files.write(file, bytes)
    ModelSpec("model.bin", Seq(file.toUri.toString), hash(bytes), Some(bytes.length.toLong))

  private def withServer[A](
      bytes: Array[Byte],
      firstChunkBytes: Int = 0,
      mirrorRequests: AtomicInteger = new AtomicInteger
  )(
      body: GatedServer => A
  ): A =
    require(firstChunkBytes >= 0 && firstChunkBytes < bytes.length)
    val requests = new AtomicInteger
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val serveModel =
      if firstChunkBytes == 0 then modelAfterGate(bytes, entered, release)
      else modelPrefixBeforeGate(bytes, firstChunkBytes, entered, release)
    val model: HttpExchange => Unit = exchange =>
      requests.incrementAndGet()
      serveModel(exchange)
    val mirror: HttpExchange => Unit = exchange =>
      mirrorRequests.incrementAndGet()
      exchange.sendResponseHeaders(200, bytes.length.toLong)
      exchange.getResponseBody.write(bytes)
    withLoopbackServer("/model" -> model, "/mirror" -> mirror)(onStop = release.countDown()): server =>
      body(GatedServer(s"http://127.0.0.1:${server.getAddress.getPort}/model", requests, entered, release))

  /** Starts a loopback server on an ephemeral port that serves each `(path, handler)` context, closing every
    * exchange after its handler, and hands it to `body`. Afterwards it runs `onStop`, then stops the server
    * and waits for its executor to terminate.
    */
  private def withLoopbackServer[A](contexts: (String, HttpExchange => Unit)*)(onStop: => Unit = ())(
      body: HttpServer => A
  ): A =
    val executor = Executors.newCachedThreadPool()
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    def stopServer(): Unit =
      onStop
      server.stop(0)
      executor.shutdownNow()
      assert(executor.awaitTermination(TimeoutSeconds, TimeUnit.SECONDS))
    Cleanup.releasingAfter(stopServer()):
      server.setExecutor(executor)
      contexts.foreach: (path, handle) =>
        server.createContext(
          path,
          exchange =>
            try handle(exchange)
            finally exchange.close()
        )
      server.start()
      body(server)

  private def modelAfterGate(bytes: Array[Byte], entered: CountDownLatch, release: CountDownLatch)(
      exchange: HttpExchange
  ): Unit =
    entered.countDown()
    if !release.await(TimeoutSeconds, TimeUnit.SECONDS) then
      throw new IOException("test response gate timed out")
    exchange.sendResponseHeaders(200, bytes.length.toLong)
    exchange.getResponseBody.write(bytes, 0, bytes.length)

  private def modelPrefixBeforeGate(
      bytes: Array[Byte],
      firstChunkBytes: Int,
      entered: CountDownLatch,
      release: CountDownLatch
  )(exchange: HttpExchange): Unit =
    exchange.sendResponseHeaders(200, bytes.length.toLong)
    exchange.getResponseBody.write(bytes, 0, firstChunkBytes)
    exchange.getResponseBody.flush()
    entered.countDown()
    if !release.await(TimeoutSeconds, TimeUnit.SECONDS) then
      throw new IOException("test response gate timed out")
    exchange.getResponseBody.write(bytes, firstChunkBytes, bytes.length - firstChunkBytes)

  test("simultaneous cached misses download once and all callers receive verified bytes"):
    withDirectory: dir =>
      val bytes = "one download, many callers".getBytes(UTF_8)
      withServer(bytes): server =>
        import server.{entered, release, requests, url}
        val poolThreads = new ConcurrentLinkedQueue[Thread]
        val pool = Executors.newFixedThreadPool(
          12,
          task =>
            val thread = new Thread(task)
            poolThreads.add(thread): Unit
            thread
        )
        val ready = new CountDownLatch(12)
        val start = new CountDownLatch(1)
        val spec = ModelSpec("model.bin", Seq(url), hash(bytes))
        def stopPool(): Unit =
          start.countDown()
          release.countDown()
          pool.shutdownNow()
          assert(pool.awaitTermination(TimeoutSeconds, TimeUnit.SECONDS))
        Cleanup.releasingAfter(stopPool()):
          val jobs = (0 until 12).map: _ =>
            pool.submit(new Callable[Either[CvError, Path]]:
              def call(): Either[CvError, Path] =
                ready.countDown()
                if !start.await(TimeoutSeconds, TimeUnit.SECONDS) then
                  throw new IllegalStateException("start timed out")
                Models.fetchCached(spec, dir.resolve("cache")))
          assert(ready.await(TimeoutSeconds, TimeUnit.SECONDS))
          start.countDown()
          assert(entered.await(TimeoutSeconds, TimeUnit.SECONDS))
          // Keep the first download in flight until every other caller is parked on the cache lock behind it.
          awaitCondition(poolThreads.asScala.count(parkedOnCacheLock) == 11)
          release.countDown()
          val results = jobs.map(_.get(15, TimeUnit.SECONDS))
          val paths = results.map(_.orFail)
          assertEquals(paths.distinct.size, 1)
          assertEquals(Files.readAllBytes(paths.head).toSeq, bytes.toSeq)
          assertEquals(requests.get(), 1)
          assertEquals(Models.fetchCached(spec, dir.resolve("cache")), results.head)
          assertEquals(requests.get(), 1)

  private def contendingFetches(
      first: ModelSpec,
      firstRoot: Path,
      second: ModelSpec,
      secondRoot: Path,
      server: GatedServer
  ): (Path, Path) =
    import server.{entered, release}
    val ownerJob = new FutureTask[Either[CvError, Path]](() => Models.fetchCached(first, firstRoot))
    val waiterJob = new FutureTask[Either[CvError, Path]](() => Models.fetchCached(second, secondRoot))
    val owner = new Thread(ownerJob, "model-cache-owner")
    val waiter = new Thread(waiterJob, "model-cache-waiter")
    owner.start()
    def stopCallers(): Unit =
      release.countDown()
      owner.interrupt()
      waiter.interrupt()
      owner.join(TimeoutMillis)
      waiter.join(TimeoutMillis)
      assert(!owner.isAlive && !waiter.isAlive, "cache callers did not terminate")
    Cleanup.releasingAfter(stopCallers()):
      val downloading = entered.await(TimeoutSeconds, TimeUnit.SECONDS)
      assert(downloading, "first download did not reach the response gate")
      waiter.start()
      // Observe actual contention, not just thread startup; an erroneous overlapping file lock can
      // complete with Left, which must fail here rather than masquerade as a successfully queued caller.
      awaitCondition(
        waiterJob.isDone || (waiter.getState == Thread.State.WAITING && waitingOnStripe(waiter))
      )
      if waiterJob.isDone then
        fail(s"second caller escaped the held stripe: ${waiterJob.get(1, TimeUnit.SECONDS)}")
      release.countDown()
      val a = ownerJob.get(15, TimeUnit.SECONDS)
      val b = waiterJob.get(15, TimeUnit.SECONDS)
      (a.orFail, b.orFail)

  test("distinct digests sharing a persistent lock stripe both succeed under contention"):
    withDirectory: dir =>
      // Sixty-five distinct candidates guarantee a pair in the 64 persistent stripes.
      val pair = (0 until 65)
        .map(i => s"stripe-collision-$i".getBytes(UTF_8))
        .groupBy(bytes => ModelCache.lockFileName(hash(bytes)))
        .values
        .find(_.size > 1)
        .orFail("a lock-stripe collision pair")
        .take(2)
      val firstBytes = pair.head
      val secondBytes = pair(1)
      val firstDigest = hash(firstBytes)
      val secondDigest = hash(secondBytes)
      assertNotEquals(firstDigest, secondDigest)
      assertEquals(ModelCache.lockFileName(firstDigest), ModelCache.lockFileName(secondDigest))
      val second = source(dir, new String(secondBytes, UTF_8))
      val root = dir.resolve("cache")
      withServer(firstBytes): server =>
        import server.{requests, url}
        val first = ModelSpec("model.bin", Seq(url), firstDigest)
        val (a, b) = contendingFetches(first, root, second, root, server)
        assertNotEquals(a, b)
        assertEquals(Files.readAllBytes(a).toSeq, firstBytes.toSeq)
        assertEquals(Files.readAllBytes(b).toSeq, secondBytes.toSeq)
        assertEquals(requests.get(), 1)
        assertEquals(lockFileCount(root), 1L)

  test("real and symlink cache roots coalesce concurrent misses into one download"):
    withDirectory: dir =>
      val root = Files.createDirectory(dir.resolve("cache"))
      val alias = TempDirs.symbolicLink(dir.resolve("alias"), root)
      val bytes = "same cache through two root paths".getBytes(UTF_8)
      withServer(bytes): server =>
        import server.{requests, url}
        val spec = ModelSpec("model.bin", Seq(url), hash(bytes))
        val (a, b) = contendingFetches(spec, root, spec, alias, server)
        assertEquals(a, entryPath(root, spec))
        assertEquals(b, entryPath(alias, spec))
        assert(Files.isSameFile(a, b))
        assertEquals(Files.readAllBytes(a).toSeq, bytes.toSeq)
        assertEquals(Files.readAllBytes(b).toSeq, bytes.toSeq)
        assertEquals(requests.get(), 1)
        assertEquals(lockFileCount(root), 1L)

  test("an already interrupted caller cannot create a cache or publish a verified temporary file"):
    withDirectory: dir =>
      val spec = source(dir, "bytes")
      val root = dir.resolve("cache")
      val (caller, callerResult) = cancelling:
        Thread.currentThread().interrupt()
        Models.fetchCached(spec, root)
        ()
      caller.join(TimeoutMillis)
      assertEquals(callerResult.get(), "interrupted:true")
      assert(!Files.exists(root))
      val temporary = Files.writeString(dir.resolve("download.part"), "new")
      val target = Files.writeString(dir.resolve("model.bin"), "old")
      val (publisher, publisherResult) = cancelling:
        Thread.currentThread().interrupt()
        ModelCache.publish(temporary, target)
        ()
      publisher.join(TimeoutMillis)
      assertEquals(publisherResult.get(), "interrupted:true")
      assertEquals(Files.readString(target), "old")
      assert(Files.exists(temporary))

  test("lock artifacts stay bounded across digest churn and filenames cannot collide with them"):
    withDirectory: dir =>
      val root = dir.resolve("cache")
      for i <- 0 until 96 do
        val original = source(dir, s"revision-$i")
        val spec = ModelSpec(".lock", original.urls, original.sha256.orFail("a pinned sha256"))
        Models.fetchCached(spec, root).orFail
      assert(lockFileCount(root) <= ModelCache.StripeCount.toLong)

  test("publication fails closed when atomic move is unsupported, preserving the old target"):
    withDirectory: dir =>
      val temporary = Files.writeString(dir.resolve("download.part"), "verified new bytes")
      val uri = URI.create("jar:" + dir.resolve("cache.zip").toUri.toString)
      Using.resource(FileSystems.newFileSystem(uri, java.util.Map.of("create", "true"))): zip =>
        val target = Files.writeString(zip.getPath("/model.bin"), "old bytes")
        intercept[AtomicMoveNotSupportedException](ModelCache.publish(temporary, target))
        assertEquals(Files.readString(target), "old bytes")
        assertEquals(Files.readString(temporary), "verified new bytes")

  test("publication atomically replaces an existing target on the same filesystem"):
    withDirectory: dir =>
      val temporary = Files.writeString(dir.resolve("download.part"), "verified new bytes")
      val target = Files.writeString(dir.resolve("model.bin"), "old bytes")
      assertEquals(ModelCache.publish(temporary, target), target)
      assertEquals(Files.readString(target), "verified new bytes")
      assert(!Files.exists(temporary))

  /** True while `thread` is parked waiting for the cache's in-JVM lock stripe. */
  private def parkedOnCacheLock(thread: Thread): Boolean =
    val state = thread.getState
    (state == Thread.State.WAITING || state == Thread.State.BLOCKED) &&
    waitingOnStripe(thread)

  /** True while `thread`'s stack is inside the cache's in-JVM stripe lock acquisition. */
  private def waitingOnStripe(thread: Thread): Boolean =
    thread.getStackTrace.exists(_.getMethodName == "lockInterruptibly")

  /** Where the cache publishes `spec` under `root`. */
  private def entryPath(root: Path, spec: ModelSpec): Path =
    root.resolve("sha256").resolve(spec.sha256.orFail("a pinned sha256")).resolve(spec.fileName)

  /** The persistent lock files the cache has created under `root`. */
  private def lockFileCount(root: Path): Long = Using.resource(Files.list(root.resolve(".locks")))(_.count())

  /** Every in-flight `.part` download anywhere under `dir`. */
  private def partFiles(dir: Path): List[Path] =
    Using.resource(Files.walk(dir))(_.iterator.asScala.filter(_.toString.endsWith(".part")).toList)

  private def awaitCondition(condition: => Boolean): Unit =
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TimeoutSeconds)
    while !condition && System.nanoTime() < deadline do Thread.sleep(10)
    assert(condition, "condition timed out")

  private def child(dir: Path, args: String*): Process =
    val classpath = ChildJvm.classpathEntries(getClass.getClassLoader).mkString(File.pathSeparator)
    new ProcessBuilder((Seq(ChildJvm.javaExecutable, "-cp", classpath, "scalacv.ModelCacheWorker") ++ args)*)
      .redirectErrorStream(true)
      .redirectOutput(dir.resolve("child-" + UUID.randomUUID() + ".log").toFile)
      .start()

  private def stop(process: Process): Unit =
    if process.isAlive then process.destroyForcibly()
    assert(process.waitFor(TimeoutSeconds, TimeUnit.SECONDS))

  private def cancelling(body: => Unit): (Thread, AtomicReference[String]) =
    val outcome = new AtomicReference[String]("not completed")
    val thread = new Thread(() =>
      try
        body
        outcome.set("returned normally")
      catch
        case _: InterruptedException => outcome.set(s"interrupted:${Thread.currentThread().isInterrupted}")
        case error: Throwable => outcome.set(error.toString)
    )
    thread.start()
    (thread, outcome)

  private def interrupted(
      thread: Thread,
      outcome: AtomicReference[String]
  ): Unit =
    thread.interrupt()
    thread.join(TimeoutMillis)
    assert(!thread.isAlive)
    assertEquals(outcome.get(), "interrupted:true")

  test("independent JVMs coalesce simultaneous misses through persistent file locks"):
    withDirectory: dir =>
      val bytes = "across processes".getBytes(UTF_8)
      withServer(bytes): server =>
        import server.{entered, release, requests, url}
        val root = dir.resolve("cache")
        val gate = dir.resolve("start")
        val ready = (0 until 2).map(i => dir.resolve(s"ready-$i"))
        val fetching = (0 until 2).map(i => dir.resolve(s"fetching-$i"))
        val processes = ready
          .zip(fetching)
          .map: (readyPath, fetchingPath) =>
            child(
              dir,
              "fetch",
              root.toString,
              url,
              hash(bytes),
              readyPath.toString,
              gate.toString,
              fetchingPath.toString
            )
        def stopProcesses(): Unit =
          release.countDown()
          Cleanup.releaseAll(processes)(stop)
        Cleanup.releasingAfter(stopProcesses()):
          awaitCondition(ready.forall(Files.exists(_)))
          Files.createFile(gate)
          assert(entered.await(TimeoutSeconds, TimeUnit.SECONDS))
          awaitCondition(fetching.forall(Files.exists(_)))
          assert(
            processes.forall(_.isAlive),
            "non-downloading child must stay blocked on the lock while the response gate is held"
          )
          assertEquals(requests.get(), 1)
          assertEquals(lockFileCount(root), 1L)
          release.countDown()
          processes.foreach: process =>
            assert(process.waitFor(TimeoutSeconds, TimeUnit.SECONDS))
            assertEquals(process.exitValue(), 0)
          assertEquals(requests.get(), 1)
          assertEquals(lockFileCount(root), 1L)

  test("interruption while waiting on another process's file lock propagates with the flag restored"):
    withDirectory: dir =>
      val spec = source(dir, "file-lock cancellation")
      val root = dir.resolve("cache")
      val locks = Files.createDirectories(root.resolve(".locks"))
      val lock = locks.resolve(ModelCache.lockFileName(spec.sha256.orFail("a pinned sha256")))
      val ready = dir.resolve("ready")
      val process = child(dir, "lock", lock.toString, ready.toString)
      var worker: Option[Thread] = None
      def stopProcess(): Unit =
        worker.foreach(_.interrupt())
        stop(process)
      // Nested so the worker is joined even when stopping the lock-holding process fails.
      Cleanup.releasingAfter(worker.foreach(_.join(TimeoutMillis))):
        Cleanup.releasingAfter(stopProcess()):
          awaitCondition(Files.exists(ready) || !process.isAlive)
          assert(
            process.isAlive && Files.exists(ready),
            "lock-holding child exited before creating ready marker"
          )
          val (thread, outcome) = cancelling { Models.fetchCached(spec, root); () }
          worker = Some(thread)
          awaitCondition(
            !thread.isAlive || thread.getStackTrace.exists(frame =>
              frame.getClassName.contains("FileChannelImpl") && frame.getMethodName == "lock"
            )
          )
          assert(
            thread.isAlive,
            s"lock waiter exited before blocking on FileChannelImpl.lock: ${outcome.get()}"
          )
          interrupted(thread, outcome)
          assert(Files.exists(lock))
          assert(!Files.exists(root.resolve("sha256")))
      Models.fetchCached(spec, root).orFail

  test("interruption cleans a download and a JVM lock waiter without trying a second mirror"):
    withDirectory: dir =>
      val bytes = "cancel me".getBytes(UTF_8)
      val local = source(dir, "cancel me")
      withServer(bytes): server =>
        import server.{entered, release, requests, url}
        val root = dir.resolve("cache")
        val spec = ModelSpec(local.fileName, url +: local.urls, hash(bytes))
        val (owner, ownerResult) = cancelling { Models.fetchCached(spec, root); () }
        var waiter: Option[Thread] = None
        try
          assert(entered.await(TimeoutSeconds, TimeUnit.SECONDS))
          val (thread, outcome) = cancelling { Models.fetchCached(spec, root); () }
          waiter = Some(thread)
          awaitCondition(waitingOnStripe(thread))
          interrupted(thread, outcome)
          interrupted(owner, ownerResult)
          assertEquals(requests.get(), 1)
          assert(!Files.exists(entryPath(root, spec)))
          assertEquals(partFiles(root), Nil)
          Models.fetchCached(local, root).orFail
        finally
          owner.interrupt()
          waiter.foreach(_.interrupt())
          release.countDown()
          owner.join(TimeoutMillis)
          waiter.foreach(_.join(TimeoutMillis))

  test("post-headers cancellation removes partial bytes, preserves a corrupt target and skips mirrors"):
    withDirectory: dir =>
      val bytes = Array.tabulate[Byte](128 * 1024)(i => (i % 251).toByte)
      val chunkSize = 32 * 1024
      val mirrors = new AtomicInteger
      withServer(bytes, firstChunkBytes = chunkSize, mirrorRequests = mirrors): server =>
        import server.{entered, release, requests, url}
        val root = dir.resolve("cache")
        val spec = ModelSpec("model.bin", Seq(url, url.stripSuffix("/model") + "/mirror"), hash(bytes))
        Files.createDirectories(entryPath(root, spec).getParent): Unit
        val target = Files.writeString(entryPath(root, spec), "existing corrupt target")
        def parts: List[Path] = partFiles(root)
        val (caller, outcome) = cancelling { Models.fetchCached(spec, root); () }
        def stopCaller(): Unit =
          caller.interrupt()
          release.countDown()
          caller.join(TimeoutMillis)
          assert(!caller.isAlive, "cancelled download caller did not terminate")
        Cleanup.releasingAfter(stopCaller()):
          val flushed = entered.await(TimeoutSeconds, TimeUnit.SECONDS)
          assert(flushed, "server did not flush the first body chunk")
          awaitCondition(parts.exists(path => Files.size(path) > 0) || !caller.isAlive)
          assert(caller.isAlive, s"download completed before cancellation: ${outcome.get()}")
          val partial = parts
          assertEquals(partial.size, 1)
          val partialBytes = Files.readAllBytes(partial.head)
          assert(partialBytes.nonEmpty && partialBytes.length <= chunkSize)
          assertEquals(partialBytes.toSeq, bytes.take(partialBytes.length).toSeq)
          assertEquals(release.getCount, 1L)
          interrupted(caller, outcome)
          assertEquals(requests.get(), 1)
          assertEquals(mirrors.get(), 0)
          assertEquals(parts, Nil)
          assertEquals(Files.readString(target), "existing corrupt target")
          release.countDown()
          assertEquals(Models.fetchCached(spec, root), Right(target))
          assertEquals(Files.readAllBytes(target).toSeq, bytes.toSeq)
          assertEquals(requests.get(), 2)
          assertEquals(mirrors.get(), 0)
          assertEquals(parts, Nil)

  test("every hit rehashes even same-size same-mtime tampering; roots remain separate namespaces"):
    withDirectory: dir =>
      val spec = source(dir, "good bytes")
      val root = dir.resolve("cache")
      val target = Models.fetchCached(spec, root).orFail
      val time = Files.getLastModifiedTime(target)
      Files.writeString(target, "evil bytes")
      Files.setLastModifiedTime(target, time)
      assertEquals(Models.fetchCached(spec, root), Right(target))
      assertEquals(Files.readString(target), "good bytes")
      Files.writeString(target, "evil bytes")
      Files.setLastModifiedTime(target, time)
      Files.delete(Path.of(URI.create(spec.urls.head)))
      val tampered = Models.fetchCached(spec, root).leftOrFail
      assert(
        tampered.isInstanceOf[CvError.LoadFailed],
        s"a tampered entry must fail as LoadFailed, got $tampered"
      )
      assertEquals(Files.readString(target), "evil bytes")
      val foreign = Models.fetchCached(spec, dir.resolve("other-namespace")).leftOrFail
      assert(
        foreign.isInstanceOf[CvError.LoadFailed],
        s"a missing source must fail as LoadFailed, got $foreign"
      )
      assertEquals(partFiles(dir), Nil)

  test("cache rejects symlinked layout components and entries instead of following them"):
    withDirectory: dir =>
      val spec = source(dir, "bytes")
      val outside = Files.createDirectory(dir.resolve("outside"))
      for component <- Seq("sha256", ".locks") do
        val root = Files.createDirectory(dir.resolve("cache-" + component))
        TempDirs.symbolicLink(root.resolve(component), outside)
        val linked = Models.fetchCached(spec, root).leftOrFail
        assert(
          linked.isInstanceOf[CvError.LoadFailed],
          s"a symlinked $component must fail as LoadFailed, got $linked"
        )
        assertEquals(Using.resource(Files.list(outside))(_.count()), 0L)
      val root = Files.createDirectory(dir.resolve("entry-cache"))
      val entry = entryPath(root, spec)
      Files.createDirectories(entry.getParent): Unit
      TempDirs.symbolicLink(entry, Path.of(URI.create(spec.urls.head)))
      val linkedEntry = Models.fetchCached(spec, root).leftOrFail
      assert(
        linkedEntry.isInstanceOf[CvError.LoadFailed],
        s"a symlinked entry must fail as LoadFailed, got $linkedEntry"
      )

  test("cached fetch rejects malformed pins and escaping filenames before creating any directories"):
    withDirectory: dir =>
      val good = source(dir, "bytes")
      val invalid = Seq(ModelSpec.unverified("model.bin", good.urls)) ++
        Seq(
          "../escape",
          " " + good.sha256.orFail("a pinned sha256"),
          good.sha256.orFail("a pinned sha256") + "\n",
          "g" * 64,
          "0" * 63
        )
          .map(pin => ModelSpec(good.fileName, good.urls, pin)) ++
        Seq("../escape", "nested/model.bin", "/absolute", "..", ".", "x\\y", "C:escape", "x\u0000y")
          .map(name => ModelSpec(name, good.urls, good.sha256.orFail("a pinned sha256")))
      invalid.zipWithIndex.foreach: (spec, i) =>
        val root = dir.resolve(s"invalid-$i")
        Models.fetchCached(spec, root).leftOrFail match
          case _: CvError.LoadFailed => ()
          case other => fail(s"$spec must fail as LoadFailed, got $other", other)
        assert(!Files.exists(root))
      val lower = Models.fetchCached(good, dir.resolve("valid"))
      assertEquals(
        Models.fetchCached(
          ModelSpec(good.fileName, good.urls, good.sha256.orFail("a pinned sha256").toUpperCase(Locale.ROOT)),
          dir.resolve("valid")
        ),
        lower
      )

  test("digest directories preserve two revisions with the same filename and legacy fetch stays flat"):
    withDirectory: dir =>
      val first = source(dir, "first revision")
      val second = source(dir, "other revision")
      val root = dir.resolve("cache")
      val a = Models.fetchCached(first, root).orFail
      val b = Models.fetchCached(second, root).orFail
      assertEquals(a, entryPath(root, first))
      assertNotEquals(a, b)
      assertEquals(Files.readString(a), "first revision")
      assertEquals(Files.readString(b), "other revision")
      assertEquals(Models.fetch(first, dir.resolve("legacy")), Right(dir.resolve("legacy/model.bin")))

  /** A loopback server whose every request runs `handle`; `body` receives the bound port. */
  private def withRawServer[A](handle: HttpExchange => Unit)(body: Int => A): A =
    withLoopbackServer("/" -> handle)(): server =>
      body(server.getAddress.getPort)

  test("legacy fetch rejects escaping, absolute and nested file names before touching the filesystem"):
    withDirectory: dir =>
      val good = source(dir, "bytes")
      val into = dir.resolve("inner")
      val absolute = dir.resolve("absolute-escape.bin")
      // The NUL name is the one `Path.resolve` itself refuses: the check must run before any path is built.
      Seq("../escaped.bin", absolute.toString, "sub/dir/model.bin", ".", "..", "x\u0000y").foreach: name =>
        val spec = ModelSpec.unverified(name, good.urls)
        Models.fetch(spec, into).leftOrFail match
          case _: CvError.LoadFailed => ()
          case other => fail(s"$name: expected Left(LoadFailed), got $other", other)
        assert(!Files.exists(into), s"$name: fetch created the target directory")
      assert(!Files.exists(dir.resolve("escaped.bin")), "an escaping name was written beside the directory")
      assert(!Files.exists(absolute), "an absolute name was written at its absolute path")

  test("an upper-case HTTP scheme takes the HTTP client path"):
    withDirectory: dir =>
      withRawServer(exchange => exchange.sendResponseHeaders(404, -1)): port =>
        val spec = ModelSpec.unverified("m.bin", Seq(s"HTTP://127.0.0.1:$port/m.bin"))
        Models.fetch(spec, dir.resolve("models")) match
          case Left(e) => assert(e.getMessage.contains("HTTP 404"), e.getMessage)
          case Right(path) => fail(s"a 404 must not produce a model at $path")

  test("a mirror that stalls mid-body is abandoned within the request budget"):
    withDirectory: dir =>
      val bytes = Array.tabulate[Byte](1000)(i => (i % 251).toByte)
      val finish = new CountDownLatch(1)
      def stall(exchange: HttpExchange): Unit =
        exchange.sendResponseHeaders(200, bytes.length.toLong)
        val out = exchange.getResponseBody
        out.write(bytes, 0, 100)
        out.flush()
        // Headers and a body prefix are on the wire; now hold the rest back for longer than the budget.
        finish.await(5, TimeUnit.SECONDS): Unit
        out.write(bytes, 100, bytes.length - 100)
      try
        withRawServer(stall): port =>
          val spec = ModelSpec.unverified("stalled.bin", Seq(s"http://127.0.0.1:$port/stalled.bin"))
          val started = System.nanoTime()
          val result = Models.fetch(spec, dir, java.time.Duration.ofMillis(500))
          val elapsedMs = (System.nanoTime() - started) / 1_000_000
          finish.countDown()
          result.leftOrFail match
            case e: CvError.LoadFailed =>
              assert(e.getMessage.contains("did not complete within"), e.getMessage)
            case other =>
              fail(s"expected LoadFailed from a stalled mirror, got $other after $elapsedMs ms", other)
          assert(elapsedMs < 3000, s"a 500 ms budget took $elapsedMs ms to expire")
          assertEquals(partFiles(dir), Nil)
      finally finish.countDown()

  test("cached fetch follows HTTP 302 redirects and falls back across HTTP 503/404 mirrors"):
    withDirectory: dir =>
      val bytes = "cached redirect and fallback".getBytes(UTF_8)
      val order = new ConcurrentLinkedQueue[String]
      val redirectTarget = "/target"
      withLoopbackServer(
        "/unavailable" -> (exchange =>
          order.add("503"): Unit
          exchange.sendResponseHeaders(503, -1L)
        ),
        "/missing" -> (exchange =>
          order.add("404"): Unit
          exchange.sendResponseHeaders(404, -1L)
        ),
        "/redirect" -> (exchange =>
          order.add("302"): Unit
          exchange.getResponseHeaders.add("Location", redirectTarget)
          exchange.sendResponseHeaders(302, -1L)
        ),
        redirectTarget -> (exchange =>
          order.add("200"): Unit
          exchange.sendResponseHeaders(200, bytes.length.toLong)
          exchange.getResponseBody.write(bytes)
        )
      )(): server =>
        val base = s"http://127.0.0.1:${server.getAddress.getPort}"
        val spec = ModelSpec(
          "model.bin",
          Seq(s"$base/unavailable", s"$base/missing", s"$base/redirect"),
          hash(bytes)
        )
        val cached = Models.fetchCached(spec, dir.resolve("cache")).orFail
        assertEquals(Files.readAllBytes(cached).toSeq, bytes.toSeq)
        assertEquals(order.asScala.toSeq, Seq("503", "404", "302", "200"))

object ModelCacheTest:

  /** How long any one gate, latch, thread or child process may take before the test fails. */
  private val TimeoutSeconds = 30L
  private val TimeoutMillis = TimeUnit.SECONDS.toMillis(TimeoutSeconds)

  /** A loopback model server whose `/model` response is held at a gate.
    *
    * @param url
    *   the gated model URL
    * @param requests
    *   how many `/model` requests the server has received
    * @param entered
    *   opened once a request has reached the gate
    * @param release
    *   opens the gate and lets the held response finish
    */
  private final case class GatedServer(
      url: String,
      requests: AtomicInteger,
      entered: CountDownLatch,
      release: CountDownLatch
  )

/** A real second JVM, with no shared Models singleton or in-memory synchronization. */
object ModelCacheWorker:
  def main(args: Array[String]): Unit =
    args(0) match
      case "fetch" =>
        Files.createFile(Path.of(args(4)))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while !Files.exists(Path.of(args(5))) && System.nanoTime() < deadline do Thread.sleep(10)
        require(Files.exists(Path.of(args(5))), "start gate timed out")
        Files.createFile(Path.of(args(6)))
        Models.fetchCached(ModelSpec("model.bin", Seq(args(2)), args(3)), Path.of(args(1))).getOrThrow: Unit
      case "lock" =>
        Using.resource(
          FileChannel.open(Path.of(args(1)), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        ): channel =>
          Using.resource(channel.lock()): _ =>
            Files.createFile(Path.of(args(2)))
            System.in.read()
      case other => throw new IllegalArgumentException(other)
