package scalacv

import java.io.RandomAccessFile
import java.nio.file.attribute.{PosixFileAttributeView, PosixFilePermissions}
import java.nio.file.{FileSystems, Files, Path}

import scala.util.Using

import org.opencv.core.{Core, CvType, Mat, Point as CvPoint, Scalar as CvScalar}
import org.opencv.imgproc.Imgproc

import scalacv.TestEither.{leftOrFail, orFail}
import scalacv.TestPlatform.PngSignature

/** The fixtures here are drawn, not loaded. The repository ships no test image and must not acquire one by
  * design, and a drawn Mat is a better fixture anyway: the assertions can name the exact pixel values a
  * lossless round trip has to preserve.
  */
class ImagesTest extends SuiteTempDirectories:

  override def beforeAll(): Unit = OpenCv.load()

  private val Width = 48
  private val Height = 32

  /** A 48x32 BGR Mat: dark grey background, a filled red square in the top-left corner. */
  private def fixture(): Mat =
    val m = Mat(Height, Width, CvType.CV_8UC3, CvScalar(20, 30, 40))
    Cleanup.releasingOnFailure(m.release()):
      Imgproc.rectangle(m, CvPoint(4, 4), CvPoint(20, 20), CvScalar(0, 0, 255), -1)
      m

  private def assertSamePixels(a: Mat, b: Mat)(using munit.Location): Unit =
    assertEquals(a.rows, b.rows)
    assertEquals(a.cols, b.cols)
    assertEquals(a.channels, b.channels)
    assertEquals(CvType.typeToString(a.`type`()), CvType.typeToString(b.`type`()))
    assertEquals(Core.norm(a, b, Core.NORM_INF), 0.0, "the images differ in at least one pixel")

  test("encode/decode round-trips a drawn Mat through PNG without losing a pixel"):
    Managed.use(fixture()): src =>
      val bytes = Images.encode(src, ".png").orFail
      assert(bytes.length > 8, "a PNG of a 48x32 image cannot be 8 bytes")
      // PNG's 8-byte magic. Asserted so a format mix-up cannot hide behind a successful decode.
      assertEquals(bytes.take(4).toSeq, PngSignature)

      Images.decode(bytes, ImreadFlags.Unchanged).orFail.use(assertSamePixels(src, _))

  test("write/read round-trips through the filesystem"):
    val file = suiteTempDirectory("scalacv-images").resolve("drawn.png")
    Managed.use(fixture()): src =>
      assertEquals(Images.write(file.toString, src), Right(()))
      assert(Files.exists(file))
      Images.read(file.toString, ImreadFlags.Unchanged).orFail.use(assertSamePixels(src, _))

  test("the Path overloads read and write through the Path's own filesystem, not its string form"):
    val zip = suiteTempDirectory("scalacv-images-zip").resolve("archive.zip")
    Using.resource(FileSystems.newFileSystem(zip, java.util.Map.of("create", "true"))): zipFs =>
      val file = zipFs.getPath("/inside", "drawn.png")
      Files.createDirectories(file.getParent)
      assert(
        !Files.exists(Path.of(file.toString)),
        "the zip entry must not resolve on the default filesystem"
      )
      Managed.use(fixture()): src =>
        assertEquals(Images.write(file, src), Right(()))
        assert(Files.exists(file))
        Images.read(file, ImreadFlags.Unchanged).orFail.use(assertSamePixels(src, _))

  test("a Path overload names the Path in its error, as the String form does"):
    val missing = suiteTempDirectory("scalacv-images").resolve("missing.png")
    assertEquals(Images.read(missing).leftOrFail, Images.read(missing.toString).leftOrFail)

  test("read honours the flags — Grayscale collapses three channels to one"):
    val file = suiteTempDirectory("scalacv-images").resolve("grey.png")
    Managed.use(fixture())(src => assertEquals(Images.write(file.toString, src), Right(())))
    val m = Images.read(file.toString, ImreadFlags.Grayscale).orFail
    assertEquals(m.use(_.channels), 1)

  test("read of a nonexistent path is a Left, not an empty Mat"):
    val missing = suiteTempDirectory("scalacv-images").resolve("definitely-not-here.png").toString
    Images.read(missing).leftOrFail match
      case CvError.DecodeFailed(path, _) => assertEquals(path, missing)
      case other => fail(s"expected DecodeFailed, got $other", other)

  test("read of a directory is a Left"):
    val dir = suiteTempDirectory("scalacv-images").toString
    Images.read(dir).leftOrFail match
      case CvError.DecodeFailed(path, _) => assertEquals(path, dir)
      case other => fail(s"expected DecodeFailed, got $other", other)

  test("read of a file that is not an image is a Left"):
    val junk = suiteTempDirectory("scalacv-images").resolve("not-an-image.png")
    Files.write(junk, "this is text, not a PNG".getBytes("UTF-8"))
    Images.read(junk).leftOrFail match
      case CvError.DecodeFailed(path, _) => assertEquals(path, junk.toString)
      case other => fail(s"expected DecodeFailed, got $other", other)

  test("read names which of the three unreadable cases happened"):
    // While read went through imread, all three came back as one empty Mat, so the message had to hedge
    // across all of them and every one of its three suggestions was wrong two times out of three. Reading
    // the bytes on the JVM makes them distinguishable; this pins that they stay distinct and keep naming
    // the file.
    val dir = suiteTempDirectory("scalacv-images")
    val missing = dir.resolve("definitely-not-here.png")
    val junk = dir.resolve("not-an-image.png")
    Files.write(junk, "this is text, not a PNG".getBytes("UTF-8"))
    val details = Seq(missing.toString, dir.toString, junk.toString).map: p =>
      Images.read(p).leftOrFail(s"a Left for '$p'") match
        case e: CvError.DecodeFailed =>
          assert(e.getMessage.contains(p), e.getMessage)
          e.details
        case other => fail(s"expected DecodeFailed, got $other", other)
    assertEquals(details.distinct.size, 3, s"the three causes must not share one message: $details")

  test("read of an empty file says the file is empty"):
    val empty = suiteTempDirectory("scalacv-images").resolve("empty.png")
    Files.createFile(empty)
    Images.read(empty.toString).leftOrFail match
      case e: CvError.DecodeFailed =>
        assert(e.details.contains("empty"), e.getMessage)
        assert(e.getMessage.contains(empty.toString), e.getMessage)
      case other => fail(s"expected DecodeFailed, got $other", other)

  test("write/read round-trips through a path containing non-ASCII characters"):
    // The JNI narrows a Java String to modified UTF-8, and OpenCV's imgcodecs passes those bytes to fopen.
    // On Windows the C runtime reads them in the ANSI code page, so any non-ASCII character named a
    // different, nonexistent file: imwrite returned false and imread returned an empty Mat, on a path that
    // was perfectly valid. Doing the I/O on the JVM removes the narrowing. This assertion holds on Linux
    // and macOS either way — POSIX open takes the bytes verbatim — so it is the pin for the Windows job.
    val dir = suiteTempDirectory("scalacv-images")
    // A JVM whose sun.jnu.encoding cannot represent these characters at all would fail below for a reason
    // that has nothing to do with the code under test, so probe for that and skip rather than fail.
    val probe = dir.resolve("проба")
    Files.createFile(probe)
    assume(Files.exists(probe), "this JVM's sun.jnu.encoding cannot represent a non-ASCII filename")

    val file = dir.resolve("фото-Zoë-日本.png")
    Managed.use(fixture()): src =>
      assertEquals(Images.write(file.toString, src), Right(()))
      assert(Files.exists(file), s"nothing was written to $file")
      Images.read(file.toString, ImreadFlags.Unchanged).orFail.use(assertSamePixels(src, _))

  test("a path the filesystem cannot represent is an error, not a file under a name nobody asked for"):
    // Path.of rejects an embedded NUL byte. Handing the same string to the JNI instead re-encoded the NUL
    // as modified UTF-8's 0xC0 0x80, which POSIX accepts, so imwrite reported success after creating a
    // file under a mangled name. InvalidPathException is a plain RuntimeException, so it also has to be
    // caught explicitly: Cv.attempt does not, and an Either-returning function must not throw it.
    // The NUL is spelled as a char rather than as a string escape, so that this source file does not
    // itself have to contain a NUL byte.
    val bad = suiteTempDirectory("scalacv-images")
      .resolve("nulbyte.png")
      .toString
      .replace("nulbyte", s"nul${0.toChar}byte")
    Managed.use(fixture()): src =>
      Images.write(bad, src).leftOrFail match
        case CvError.EncodeFailed(path, _) => assertEquals(path, bad)
        case other => fail(s"expected EncodeFailed, got $other", other)
    Images.read(bad).leftOrFail match
      case CvError.DecodeFailed(path, _) => assertEquals(path, bad)
      case other => fail(s"expected DecodeFailed, got $other", other)

  test("encode with an extension OpenCV has no encoder for is EncodeFailed, not a throw"):
    Managed.use(fixture()): src =>
      // imencode would throw CvException here; haveImageWriter catches it first. The failure must be the
      // same EncodeFailed a caller matches for the unwritable-path case, not a leaked-through NativeCall.
      Images.encode(src, ".notaformat").leftOrFail match
        case _: CvError.EncodeFailed => ()
        case other => fail(s"expected EncodeFailed, got $other", other)

  test("encode adds the leading period imencode requires"):
    Managed.use(fixture()): src =>
      val withDot = Images.encode(src, ".png")
      val without = Images.encode(src, "png")
      withDot.orFail
      assertEquals(without.map(_.toSeq), withDot.map(_.toSeq))

  test("write to an unwritable path is a Left"):
    // A parent directory that does not exist: Files.write throws NoSuchFileException, which write() must
    // report as its own cause rather than as the generic I/O failure or the not-writable one.
    val bad = suiteTempDirectory("scalacv-images").resolve("no-such-subdir").resolve("out.png").toString
    Managed.use(fixture()): src =>
      Images.write(bad, src).leftOrFail match
        case CvError.EncodeFailed(path, details) =>
          assertEquals(path, bad)
          assertEquals(details, "the parent directory does not exist")
        case other => fail(s"expected EncodeFailed, got $other", other)

  test("write into a read-only directory says the destination is not writable"):
    val dir = suiteTempDirectory("scalacv-images")
    assume(
      Files.getFileStore(dir).supportsFileAttributeView(classOf[PosixFileAttributeView]),
      "this filesystem has no POSIX permissions"
    )
    val bad = dir.resolve("out.png").toString
    // Restored before the suite deletes the tree, so the cleanup is not refused by the test's own lock-out.
    Cleanup.releasingAfter(
      Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------")): Unit
    ):
      Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-x------"))
      assume(!Files.isWritable(dir), "this account can write into a read-only directory (root?)")
      Managed.use(fixture()): src =>
        Images.write(bad, src).leftOrFail match
          case CvError.EncodeFailed(path, details) =>
            assertEquals(path, bad)
            assertEquals(details, "the destination is not writable")
          case other => fail(s"expected EncodeFailed, got $other", other)

  test("write to a read-only ZipFileSystem returns Left(EncodeFailed)"):
    val zip = suiteTempDirectory("scalacv-images-ro-zip").resolve("readonly.zip")
    Using.resource(FileSystems.newFileSystem(zip, java.util.Map.of("create", "true")))(_ => ())
    Using.resource(FileSystems.newFileSystem(zip, java.util.Map.of("accessMode", "readOnly"))): roFs =>
      val target = roFs.getPath("/out.png")
      Managed.use(fixture()): src =>
        Images.write(target, src).leftOrFail match
          case CvError.EncodeFailed(path, details) =>
            assertEquals(path, target.toString)
            assertEquals(details, "the destination filesystem is read-only")
          case other => fail(s"expected EncodeFailed, got $other", other)
      Using.resource(Image.blank(8, 8, Scalar.Black)): img =>
        img.write(target).leftOrFail match
          case CvError.EncodeFailed(path, details) =>
            assertEquals(path, target.toString)
            assertEquals(details, "the destination filesystem is read-only")
          case other => fail(s"expected EncodeFailed, got $other", other)

  test("write with an unknown extension is EncodeFailed — the throwing failure mode"):
    val bad = suiteTempDirectory("scalacv-images").resolve("out.notaformat").toString
    Managed.use(fixture()): src =>
      Images.write(bad, src).leftOrFail match
        case _: CvError.EncodeFailed => ()
        case other => fail(s"expected EncodeFailed, got $other", other)

  test("encode of an empty Mat is EncodeFailed, not NativeCall"):
    Managed.use(Mat()): empty =>
      Images.encode(empty, ".png").leftOrFail match
        case e: CvError.EncodeFailed => assert(e.getMessage.contains("empty"), e.getMessage)
        case other => fail(s"expected EncodeFailed, got $other", other)

  test("encode of a 2-channel Mat is EncodeFailed"):
    Managed.use(Mat.zeros(8, 8, CvType.CV_8UC2)): two =>
      Images.encode(two, ".png").leftOrFail match
        case e: CvError.EncodeFailed => assert(e.getMessage.contains("2-channel"), e.getMessage)
        case other => fail(s"expected EncodeFailed, got $other", other)

  test("write of an empty Mat is EncodeFailed naming the path"):
    val file = suiteTempDirectory("scalacv-images").resolve("empty.png").toString
    Managed.use(Mat()): empty =>
      Images.write(file, empty).leftOrFail match
        case e: CvError.EncodeFailed =>
          assertEquals(e.path, file)
          assert(!Files.exists(Path.of(file)), "a failed encode must not touch the destination")
        case other => fail(s"expected EncodeFailed, got $other", other)

  test("a file above 2 GB is a Left, not an OutOfMemoryError"):
    val huge = suiteTempDirectory("scalacv-images").resolve("huge.png")
    Cleanup.releasingAfter(Files.deleteIfExists(huge): Unit):
      Using.resource(RandomAccessFile(huge.toFile, "rw"))(_.setLength(3L << 30))
      assume(Files.size(huge) == (3L << 30), "this filesystem did not produce a 3 GB sparse file")
      Images.read(huge.toString).leftOrFail match
        case e: CvError.DecodeFailed => assert(e.getMessage.contains("2 GB"), e.getMessage)
        case other => fail(s"expected DecodeFailed, got $other", other)

  test("decode of garbage is a Left"):
    val garbage = Array.tabulate(64)(i => (i * 7).toByte)
    Images.decode(garbage).leftOrFail match
      case _: CvError.DecodeFailed => ()
      case other => fail(s"expected DecodeFailed, got $other", other)

  test("decode of an empty array is a Left"):
    Images.decode(Array.empty[Byte]).leftOrFail match
      case _: CvError.DecodeFailed => ()
      case other => fail(s"expected DecodeFailed, got $other", other)

  test("a decoded Mat is caller-owned and releasable"):
    Managed.use(fixture()): src =>
      val bytes = Images.encode(src).orFail
      val decoded = Images.decode(bytes).orFail
      assert(decoded.get.dataAddr() != 0L)
      decoded.release()
      assert(decoded.isReleased)
      // The source must be untouched: nothing here aliases or frees the receiver.
      assert(src.dataAddr() != 0L, "encode must not release the Mat it was given")
