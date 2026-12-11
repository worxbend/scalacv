package scalacv

import java.nio.file.{Files, Path}
import java.security.MessageDigest

import scala.jdk.CollectionConverters.*
import scala.util.Using

import scalacv.Rejects.rejects
import scalacv.TestEither.{leftOrFail, orFail}
import scalacv.vision.*

/** The Models downloader and its ModelSpec, tested offline through `file://` URLs. */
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
