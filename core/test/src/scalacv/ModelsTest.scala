package scalacv

import java.io.IOException
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{FileAlreadyExistsException, Files, Path}
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ConcurrentLinkedQueue, Executors, TimeUnit}

import scala.collection.immutable.ArraySeq
import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*
import scala.util.Using

import com.sun.net.httpserver.{HttpExchange, HttpServer}

import scalacv.Rejects.rejects
import scalacv.TestEither.{leftOrFail, orFail}
import scalacv.vision.*

/** The Models downloader and its ModelSpec, tested offline through `file://` URLs and a loopback server. */
class ModelsTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  /** Runs `body` against a throwaway "model" that lives entirely on the local filesystem.
    *
    * Every Models.fetch test needs the same three things: a source file to download *from* (served over a
    * `file://` URL, so the tests never touch the network), the SHA-256 of that file's bytes so a spec can pin
    * it, and an empty destination directory to download *into*. They also all need the same cleanup, and the
    * recursive delete of the destination directory is the fiddly part: a directory has to be emptied before
    * it can be removed, hence walking it in reverse order so children go before their parents. Writing that
    * out once here keeps each test down to the behaviour it is actually asserting, and means a mistake in the
    * cleanup can only be made in one place.
    *
    * The body receives `(source, sha256, into)`; the cleanup runs even when the body fails.
    */
  private def withModelSource[A](content: String = "a pretend model")(body: (Path, String, Path) => A): A =
    val bytes = content.getBytes
    val sha = MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"$b%02x").mkString
    TempDirs.withTempFile("scalacv-model-src", ".bin", bytes): src =>
      TempDirs.withTempDirectory("scalacv-models")(into => body(src, sha, into))

  test("Models.fetch downloads from a file:// URL, verifies the checksum, and is idempotent"):
    withModelSource() { (src, sha, into) =>
      val spec = ModelSpec("model.bin", Seq(src.toUri.toString), sha)
      val first = Models.fetch(spec, into)
      first.orFail
      assert(Files.isRegularFile(into.resolve("model.bin")))
      // Idempotent: the second call verifies the existing file and returns it.
      assertEquals(Models.fetch(spec, into), first)
    }

  test(
    "Models.fetch into the working directory, given as an empty relative path, stages and returns the file"
  ):
    withModelSource() { (src, sha, _) =>
      // A unique name, because `Path.of("")` is the test JVM's working directory, which is shared.
      val fileName = s"scalacv-relative-${java.util.UUID.randomUUID()}.bin"
      val into = Path.of("")
      Cleanup.releasingAfter(Files.deleteIfExists(into.resolve(fileName)): Unit):
        val fetched = Models.fetch(ModelSpec(fileName, Seq(src.toUri.toString), sha), into).orFail
        assertEquals(fetched, into.resolve(fileName))
        assert(Files.isRegularFile(fetched))
    }

  test("Models.fetch reports a pinned-size mismatch as a size, not as a checksum failure"):
    // This is the LFS-pointer / HTML-error-page case: the server answers 200 with something that is not the
    // model. Both checks reject it, but only one of them tells the reader what happened, and the size check
    // gets there without hashing a file that was never the model.
    withModelSource() { (src, sha, into) =>
      val size = Files.size(src)
      val wrongSize = ModelSpec("m.bin", Seq(src.toUri.toString), sha, sizeBytes = Some(size + 1))
      Models.fetch(wrongSize, into) match
        case Right(p) => fail(s"a size mismatch must fail, got $p")
        case Left(e) =>
          assert(e.getMessage.contains("bytes"), s"the error should name the size, got: ${e.getMessage}")
          assert(
            !e.getMessage.contains("SHA-256 mismatch"),
            s"a wrong size must not be reported as tampering, got: ${e.getMessage}"
          )
      // The right size and the right hash still pass, so the check is not simply always-fail.
      val exact = ModelSpec("m.bin", Seq(src.toUri.toString), sha, sizeBytes = Some(size))
      Models.fetch(exact, into).orFail
    }

  test("Models.fetch treats a cached file that no longer verifies as a miss and re-downloads"):
    // The cache check must never throw past the Either, and a stale or corrupted cache entry must not be
    // handed back as if it were the model.
    withModelSource() { (src, sha, into) =>
      val spec = ModelSpec("model.bin", Seq(src.toUri.toString), sha)
      Models.fetch(spec, into).orFail
      // Corrupt the cached copy: the next fetch must notice and replace it, not return it.
      Files.write(into.resolve("model.bin"), "not the model any more".getBytes)
      Models.fetch(spec, into).orFail
      assertEquals(Files.readAllBytes(into.resolve("model.bin")).toSeq, Files.readAllBytes(src).toSeq)
    }

  test("Models.fetch rejects a checksum mismatch and an unreachable source"):
    withModelSource("content") { (src, _, into) =>
      val wrongHash = ModelSpec("m.bin", Seq(src.toUri.toString), "00" * 32)
      val mismatch = Models.fetch(wrongHash, into).leftOrFail
      assert(
        mismatch.isInstanceOf[CvError.LoadFailed],
        s"a checksum mismatch must fail as LoadFailed, got $mismatch"
      )
      assert(
        mismatch.getMessage.contains(src.toUri.toString),
        s"names the mirror URL: ${mismatch.getMessage}"
      )
      assert(!mismatch.getMessage.contains(".part"), s"does not name the temp file: ${mismatch.getMessage}")
      val missing = ModelSpec.unverified("n.bin", Seq("file:///no/such/model.bin"))
      val unreachable = Models.fetch(missing, into).leftOrFail
      assert(
        unreachable.isInstanceOf[CvError.LoadFailed],
        s"an unreachable source must fail as LoadFailed, got $unreachable"
      )
    }

  test("Models.fetch rejects a malformed pinned SHA-256 before downloading anything"):
    withModelSource() { (src, sha, into) =>
      val spec = ModelSpec("m.bin", Seq(src.toUri.toString), sha.take(63))
      Models.fetch(spec, into).leftOrFail match
        case e: CvError.LoadFailed =>
          assert(
            e.getMessage.contains("64 hex digits"),
            s"the malformed hash must be named, got: ${e.getMessage}"
          )
        case other => fail(s"expected LoadFailed, got $other", other)
      assert(!Files.exists(into.resolve("m.bin")), "a malformed hash must not download the model")
    }

  test("the YuNet spec carries the same file and checksum FaceDetect pins"):
    assertEquals(FaceDetect.modelSpec.fileName, FaceDetect.ModelFileName)
    assertEquals(FaceDetect.modelSpec.sha256, Some(FaceDetect.ModelSha256))

  test(
    "Models.fetch falls through a dead mirror to the next one, and when every mirror fails names each of them in order"
  ):
    withModelSource() { (src, sha, into) =>
      val dead = "file:///no/such/dir/first.bin"
      val dead2 = "file:///no/such/dir/second.bin"
      val spec = ModelSpec("m.bin", Seq(dead, src.toUri.toString), sha)
      Models.fetch(spec, into).orFail
      assertEquals(Files.readAllBytes(into.resolve("m.bin")).toSeq, Files.readAllBytes(src).toSeq)

      Models.fetch(ModelSpec.unverified("n.bin", Seq(dead, dead2)), into).leftOrFail match
        case e: CvError.LoadFailed =>
          val msg = e.getMessage
          assert(
            msg.contains("first.bin") && msg.contains("second.bin"),
            s"every mirror must be named, got: $msg"
          )
          assert(
            msg.indexOf("first.bin") < msg.indexOf("second.bin"),
            s"mirrors must be listed in order, got: $msg"
          )
        case other => fail(s"expected LoadFailed, got $other", other)
    }

  test(
    "Models.fetch reports an unusable destination as a Left, and a rejected download leaves neither a target nor a .part file behind"
  ):
    withModelSource() { (src, sha, into) =>
      // A regular file standing where the directory should be: createDirectories refuses it on every JDK/OS,
      // unlike a permission-based failure, which root would sail through.
      TempDirs.withTempFile("scalacv-not-a-dir", ""): notADir =>
        Models.fetch(ModelSpec("m.bin", Seq(src.toUri.toString), sha), notADir).leftOrFail match
          case e: CvError.LoadFailed =>
            assert(
              e.getMessage.contains("download directory"),
              s"the failing stage must be named, got: ${e.getMessage}"
            )
          case other => fail(s"expected LoadFailed, got $other", other)

      val rejected = ModelSpec("m.bin", Seq(src.toUri.toString), "00" * 32)
      val mismatch = Models.fetch(rejected, into).leftOrFail
      assert(
        mismatch.isInstanceOf[CvError.LoadFailed],
        s"a checksum mismatch must fail as LoadFailed, got $mismatch"
      )
      assert(!Files.exists(into.resolve("m.bin")), "a rejected download must not be moved into place")
      val leftovers = Using.resource(Files.list(into))(_.iterator.asScala.map(_.getFileName.toString).toList)
      assert(leftovers.forall(!_.endsWith(".part")), s"the temp file must be cleaned up, found: $leftovers")
    }

  test(
    "ModelSpec rejects an empty file name, an empty mirror list and a non-positive pinned size; unverified pins nothing"
  ):
    rejects("a model needs a file name")(ModelSpec("", Seq("file:///x"), "00" * 32))
    rejects("a model needs at least one URL")(ModelSpec("m.bin", Seq.empty, "00" * 32))
    rejects("a model's pinned size must be positive")(
      ModelSpec("m.bin", Seq("file:///x"), "00" * 32, sizeBytes = Some(0L))
    )
    rejects("a model needs at least one URL")(ModelSpec.unverified("m.bin", Seq.empty))
    val u = ModelSpec.unverified("m.bin", Seq("file:///x"))
    assertEquals(u.sha256, None)
    assertEquals(u.sizeBytes, None)

  private def withHttpContexts[A](contexts: (String, HttpExchange => Unit)*)(usePort: Int => A): A =
    val executor = Executors.newCachedThreadPool()
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    def stopServer(): Unit =
      server.stop(0)
      executor.shutdownNow()
      assert(executor.awaitTermination(10L, TimeUnit.SECONDS))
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
      usePort(server.getAddress.getPort)

  private def withHttpStatusServer[A](
      statusCode: Int,
      body: Array[Byte] = Array.emptyByteArray,
      headers: Seq[(String, String)] = Seq.empty
  )(
      usePort: Int => A
  ): A =
    withHttpContexts(
      "/" -> (exchange =>
        headers.foreach((name, value) => exchange.getResponseHeaders.add(name, value))
        val length = if body.isEmpty then -1L else body.length.toLong
        exchange.sendResponseHeaders(statusCode, length)
        if body.nonEmpty then exchange.getResponseBody.write(body)
      )
    )(usePort)

  private def assertHttpRejected(spec: ModelSpec, into: Path, expectedStatus: Int): Unit =
    Models.fetch(spec, into).leftOrFail match
      case e: CvError.LoadFailed =>
        assert(
          e.getMessage.contains(s"HTTP $expectedStatus"),
          s"expected HTTP $expectedStatus: ${e.getMessage}"
        )
        assert(!e.getMessage.contains("SHA-256 mismatch"), s"unexpected checksum error: ${e.getMessage}")
      case other => fail(s"expected LoadFailed, got $other", other)
    assert(!Files.exists(into.resolve(spec.fileName)), "rejected HTTP status must not write target")
    val leftovers = Using.resource(Files.list(into))(_.iterator.asScala.map(_.getFileName.toString).toList)
    assert(leftovers.forall(!_.endsWith(".part")), s"temp file must be cleaned up, found: $leftovers")

  test("Models.fetch rejects unfollowed 3xx HTTP responses for both verified and unverified specs"):
    val cases = Seq(
      // A redirect loop exhausts HttpClient's 5-hop limit and surfaces the 302 response to Models.download.
      (302, "redirect".getBytes(UTF_8), Seq("Location" -> "/model.bin")),
      (304, Array.emptyByteArray, Seq.empty)
    )
    for (status, body, headers) <- cases do
      withHttpStatusServer(status, body, headers): port =>
        withModelSource() { (src, sha, into) =>
          val url = s"http://127.0.0.1:$port/model.bin"
          assertHttpRejected(ModelSpec("verified.bin", Seq(url), sha), into, status)
          assertHttpRejected(ModelSpec.unverified("unverified.bin", Seq(url)), into, status)
          // A non-2xx mirror still falls through to the next healthy mirror.
          val fallback = ModelSpec("fallback.bin", Seq(url, src.toUri.toString), sha)
          Models.fetch(fallback, into).orFail
          assertEquals(Files.readAllBytes(into.resolve("fallback.bin")).toSeq, Files.readAllBytes(src).toSeq)
        }

  test("Models.fetch follows HTTP 302 redirects and verifies SHA-256 on the final payload"):
    withModelSource("redirected model bytes") { (src, sha, into) =>
      val bytes = Files.readAllBytes(src)
      val targetHits = new AtomicInteger
      val targetPath = "/target"
      withHttpContexts(
        "/redirect" -> (exchange =>
          exchange.getResponseHeaders.add("Location", targetPath)
          exchange.sendResponseHeaders(302, -1L)
        ),
        targetPath -> (exchange =>
          targetHits.incrementAndGet(): Unit
          exchange.sendResponseHeaders(200, bytes.length.toLong)
          exchange.getResponseBody.write(bytes)
        )
      ): port =>
        val redirectUrl = s"http://127.0.0.1:$port/redirect"
        val fetched = Models.fetch(ModelSpec("model.bin", Seq(redirectUrl), sha), into).orFail
        assertEquals(Files.readAllBytes(fetched).toSeq, bytes.toSeq)
        assertEquals(targetHits.get(), 1)

        val mismatched = Models.fetch(ModelSpec("tampered.bin", Seq(redirectUrl), "00" * 32), into).leftOrFail
        mismatched match
          case e: CvError.LoadFailed =>
            assert(e.getMessage.contains("SHA-256 mismatch"), e.getMessage)
          case other => fail(s"expected LoadFailed, got $other", other)
        assert(!Files.exists(into.resolve("tampered.bin")))
        val leftovers =
          Using.resource(Files.list(into))(_.iterator.asScala.map(_.getFileName.toString).toList)
        assert(leftovers.forall(!_.endsWith(".part")), s"temp file must be cleaned up, found: $leftovers")
    }

  test(
    "Models.fetch falls back across HTTP 503 and 404 mirrors to a healthy mirror and reports failures in order"
  ):
    withModelSource("healthy mirror bytes") { (src, sha, into) =>
      val bytes = Files.readAllBytes(src)
      val attempts = new ConcurrentLinkedQueue[String]
      withHttpContexts(
        "/unavailable" -> (exchange =>
          attempts.add("503"): Unit
          exchange.sendResponseHeaders(503, -1L)
        ),
        "/missing" -> (exchange =>
          attempts.add("404"): Unit
          exchange.sendResponseHeaders(404, -1L)
        ),
        "/ok" -> (exchange =>
          attempts.add("200"): Unit
          exchange.sendResponseHeaders(200, bytes.length.toLong)
          exchange.getResponseBody.write(bytes)
        )
      ): port =>
        val base = s"http://127.0.0.1:$port"
        val spec = ModelSpec("model.bin", Seq(s"$base/unavailable", s"$base/missing", s"$base/ok"), sha)
        val fetched = Models.fetch(spec, into).orFail
        assertEquals(Files.readAllBytes(fetched).toSeq, bytes.toSeq)
        assertEquals(attempts.asScala.toSeq, Seq("503", "404", "200"))

        val failed =
          Models.fetch(ModelSpec("none.bin", Seq(s"$base/unavailable", s"$base/missing"), sha), into)
        failed.leftOrFail match
          case e: CvError.LoadFailed =>
            val msg = e.getMessage
            assert(msg.contains("HTTP 503") && msg.contains("HTTP 404"), msg)
            assert(msg.indexOf("HTTP 503") < msg.indexOf("HTTP 404"), msg)
          case other => fail(s"expected LoadFailed, got $other", other)
        assert(!Files.exists(into.resolve("none.bin")))
    }

  test("ModelSpec.apply and unverified defensively copy urls from mutable-backed sequences"):
    val backing = Array("file:///first.bin", "file:///second.bin")
    val verifiedFromArray = ModelSpec("m.bin", ArraySeq.unsafeWrapArray(backing), "00" * 32)
    val unverifiedFromArray = ModelSpec.unverified("m.bin", ArraySeq.unsafeWrapArray(backing))
    backing(0) = "file:///tampered.bin"
    assertEquals(verifiedFromArray.urls, Seq("file:///first.bin", "file:///second.bin"))
    assertEquals(unverifiedFromArray.urls, Seq("file:///first.bin", "file:///second.bin"))

    val buffer = ArrayBuffer("file:///first.bin")
    val bufferView = new scala.collection.immutable.Seq[String]:
      def iterator: Iterator[String] = buffer.iterator
      def apply(idx: Int): String = buffer(idx)
      def length: Int = buffer.length
    val verifiedFromBuffer = ModelSpec("m.bin", bufferView, "00" * 32)
    val unverifiedFromBuffer = ModelSpec.unverified("m.bin", bufferView)
    buffer.clear()
    assertEquals(verifiedFromBuffer.urls, Seq("file:///first.bin"))
    assertEquals(unverifiedFromBuffer.urls, Seq("file:///first.bin"))

  test("Models.fetch and fetchCached preserve underlying exceptions on getSuppressed"):
    TempDirs.withTempFile("scalacv-not-a-dir", ""): notADir =>
      val spec = ModelSpec("m.bin", Seq("file:///x"), "00" * 32)
      Models.fetch(spec, notADir).leftOrFail match
        case e: CvError.LoadFailed =>
          assertEquals(e.resource, notADir.toString)
          assert(e.details.startsWith("could not create the download directory: "), e.details)
          assertEquals(e.getMessage, s"could not load '$notADir': ${e.details}")
          assertEquals(e.getSuppressed.length, 1)
          assert(e.getSuppressed.head.isInstanceOf[FileAlreadyExistsException], e.getSuppressed.toSeq)
        case other => fail(s"expected LoadFailed, got $other", other)

      Models.fetchCached(spec, notADir).leftOrFail match
        case e: CvError.LoadFailed =>
          assertEquals(e.resource, notADir.toString)
          assert(e.details.startsWith("could not access model cache: "), e.details)
          assertEquals(e.getMessage, s"could not load '$notADir': ${e.details}")
          assertEquals(e.getSuppressed.length, 1)
          assert(e.getSuppressed.head.isInstanceOf[FileAlreadyExistsException], e.getSuppressed.toSeq)
        case other => fail(s"expected LoadFailed, got $other", other)

  test("Models.fetch preserves per-mirror CvErrors and underlying download exceptions on getSuppressed"):
    withModelSource("wrong content") { (src, _, into) =>
      withHttpStatusServer(503): port =>
        val dead = "file:///no/such/dir/missing.bin"
        val httpUrl = s"http://127.0.0.1:$port/model.bin"
        val mismatchUrl = src.toUri.toString
        val spec = ModelSpec("m.bin", Seq(dead, httpUrl, mismatchUrl), "00" * 32)
        Models.fetch(spec, into).leftOrFail match
          case e: CvError.LoadFailed =>
            assertEquals(e.resource, "m.bin")
            assert(e.details.startsWith("could not be downloaded from any source.\n  "), e.details)
            val mirrorErrors = e.getSuppressed.toVector.collect { case err: CvError.LoadFailed => err }
            assertEquals(mirrorErrors.length, 3)
            assertEquals(mirrorErrors.map(_.resource), Vector(dead, httpUrl, mismatchUrl))
            assert(
              mirrorErrors(0).getSuppressed.exists(_.isInstanceOf[IOException]),
              mirrorErrors(0).getSuppressed.toSeq
            )
            assert(mirrorErrors(1).details.contains("HTTP 503"), mirrorErrors(1).details)
            assert(
              mirrorErrors(1).getSuppressed.exists(_.isInstanceOf[IOException]),
              mirrorErrors(1).getSuppressed.toSeq
            )
            assert(mirrorErrors(2).details.contains("SHA-256 mismatch"), mirrorErrors(2).details)
            val mirrorLines = mirrorErrors.map(Causes.describe).mkString("\n  ")
            assertEquals(e.details, s"could not be downloaded from any source.\n  $mirrorLines")
          case other => fail(s"expected LoadFailed, got $other", other)
    }
