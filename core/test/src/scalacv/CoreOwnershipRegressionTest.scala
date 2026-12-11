package scalacv

import java.nio.file.Files

import scala.util.control.ControlThrowable

import org.opencv.core.{CvException, CvType, Mat}
import org.opencv.objdetect.CascadeClassifier
import org.opencv.videoio.VideoCapture

import scalacv.TestEither.orFail

private final class FailingBatchCapture extends VideoCapture:
  private var reads = 0
  override def isOpened(): Boolean = true
  override def read(frame: Mat): Boolean =
    reads += 1
    if reads == 2 then throw CvException("injected decoder failure")
    frame.create(8, 8, CvType.CV_8UC3)
    true

class CoreOwnershipRegressionTest extends munit.FunSuite:
  override def beforeAll(): Unit = OpenCv.load()

  test("framesCopied rolls back clones acquired before a later decoder failure"):
    val capture = new FailingBatchCapture
    var first: Option[Managed[Mat]] = None
    var pixels: Option[Mat] = None
    try
      intercept[CvError.NativeCall]:
        Video.framesCopied(capture): frames =>
          first = Some(frames.next())
          pixels = first.map(_.get)
          frames.next()
      assertEquals(pixels.get.dataAddr(), 0L)
      assert(first.get.isReleased)
    finally
      first.foreach(_.release())
      capture.release()

  private def camera(capture: VideoCapture): Camera =
    val constructor = classOf[Camera].getDeclaredConstructor(classOf[Managed[?]], classOf[String])
    constructor.setAccessible(true)
    val handle = Managed(capture)
    Cleanup.releasingOnFailure(handle.release())(constructor.newInstance(handle, "injected"))

  test("snapshot reports decoder failures through its Either boundary"):
    val source = camera(new FailingBatchCapture)
    try
      source.snapshot().orFail.close()
      assert(source.snapshot().left.toOption.exists(_.isInstanceOf[CvError.NativeCall]))
    finally source.close()

  test("negative brightness saturates at zero rather than reflecting"):
    val image = Image.blank(2, 2, Scalar(10, 10, 10)).adjust(brightness = -20)
    try assertEquals(image.mat.get(0, 0).toSeq, Seq(0.0, 0.0, 0.0))
    finally image.close()

  test("native delete lookup failure leaves a subclass pointer recoverable"):
    val classifier = new CascadeClassifier() {}
    val address = classifier.getNativeObjAddr
    try
      intercept[CvError.NativesMissing](Releasable.nativeHandle[CascadeClassifier].release(classifier))
      assertEquals(classifier.getNativeObjAddr, address)
    finally
      // Clean up even against the broken implementation, which has already erased the pointer.
      val field = classOf[CascadeClassifier].getDeclaredField("nativeObj")
      field.setAccessible(true)
      field.setLong(classifier, 0L)
      val delete = classOf[CascadeClassifier].getDeclaredMethod("delete", classOf[Long])
      delete.setAccessible(true)
      delete.invoke(null, Long.box(address)): Unit

  test("an interrupted model download stops before a succeeding mirror and removes its temporary file"):
    TempDirs.withTempDirectory("scalacv-interrupt-"): dir =>
      TempDirs.withTempDirectory("scalacv-mirror-"): mirrorDir =>
        try
          val source = Files.write(mirrorDir.resolve("mirror.bin"), Array[Byte](1, 2, 3))
          val spec = ModelSpec.unverified("model.bin", Seq("http://127.0.0.1:1/model", source.toUri.toString))
          Thread.currentThread().interrupt()
          var interrupted = false
          try Models.fetch(spec, dir)
          catch case _: InterruptedException => interrupted = true
          assert(interrupted, "cancellation must propagate instead of trying the file mirror")
          assert(Thread.currentThread().isInterrupted)
          assert(!Files.exists(dir.resolve("model.bin")))
          scala.util.Using.resource(Files.list(dir))(paths => assertEquals(paths.count(), 0L))
        finally Thread.interrupted(): Unit

  test("scope follows copies, in-place moves, identities and managed pipelines"):
    scala.util.Using.resource(new Image.Scope): scope =>
      val root = scope.own(Image.blank(8, 8))
      val branch = root.copy.gray
      val painted = root.blur(0).drawRect(Rect(0, 0, 2, 2))
      val pipeline = painted.managed.pipe(_.cvtColor(ColorConversion.BgrToGray))
      val rawBranch = branch.mat
      val rawPipeline = pipeline.get
      assertEquals(scope.activeCount, 2)
      scope.close()
      assertEquals(rawBranch.dataAddr(), 0L)
      assertEquals(rawPipeline.dataAddr(), 0L)
      assert(pipeline.isReleased)
      assertEquals(scope.activeCount, 0)
      scope.close()

  test("scope stores only active owners during a long consuming chain"):
    val scope = new Image.Scope
    var image = scope.own(Image.blank(2, 2))
    try
      for _ <- 0 until 10000 do
        image = image.blur(0)
        assertEquals(scope.activeCount, 1)
      image.close()
      assertEquals(scope.activeCount, 0)
    finally scope.close()

  test("detach explicitly escapes while leaving copy branches scoped"):
    var branch: Option[Mat] = None
    val escaped = Image.scoped(Image.blank(2, 2)): image =>
      branch = Some(image.copy.mat)
      image.detach
    try
      assertEquals(escaped.width, 2)
      assertEquals(branch.get.dataAddr(), 0L)
    finally escaped.close()

  test("moves preserve a custom release strategy exactly once"):
    var releases = 0
    val raw = Mat(2, 2, CvType.CV_8UC3)
    val managed = Managed(raw)(using
      mat =>
        releases += 1; mat.release()
    )
    scala.util.Using.resource(new Image.Scope): scope =>
      val image = scope.own(Image.wrap(managed))
      val moved = image.blur(0).drawRect(Rect(0, 0, 1, 1)).managed
      assertEquals(releases, 0)
      scope.close()
      assertEquals(releases, 1)
      assertEquals(raw.dataAddr(), 0L)
      moved.release()
      assertEquals(releases, 1)

  test("a failing paint preserves its primary failure and the custom releaser"):
    val primary = IllegalArgumentException("drawing")
    val cleanup = RuntimeException("cleanup")
    var releases = 0
    val image = Image.wrap(
      Managed(Mat(2, 2, CvType.CV_8UC3))(using
        mat =>
          releases += 1
          mat.release()
          throw cleanup
      )
    )
    val observed = intercept[IllegalArgumentException](image.paint(_ => throw primary))
    assert(observed eq primary)
    assertEquals(observed.getSuppressed.toSeq, Seq(cleanup))
    assertEquals(releases, 1)

  test("a failed input cleanup rolls back a successfully allocated pipe output"):
    val cleanup = RuntimeException("cleanup")
    val input = Managed(Mat(2, 2, CvType.CV_8UC3))(using
      mat =>
        mat.release(); throw cleanup
    )
    var output: Option[Mat] = None
    val observed = intercept[RuntimeException]:
      input.pipe: source =>
        val next = source.cvtColor(ColorConversion.BgrToGray)
        output = Some(next.get)
        next
    assert(observed eq cleanup)
    assertEquals(output.get.dataAddr(), 0L)

  test("scope cleanup attempts every owner and suppresses failures on the body"):
    val primary = IllegalArgumentException("body")
    val cleanup = RuntimeException("cleanup")
    var released = 0
    val observed = intercept[IllegalArgumentException]:
      scala.util.Using.resource(new Image.Scope): scope =>
        scope.own(
          Image.wrap(
            Managed(Mat())(using
              mat =>
                released += 1; mat.release()
            )
          )
        )
        scope.own(
          Image.wrap(
            Managed(Mat())(using
              mat =>
                released += 1; mat.release(); throw cleanup
            )
          )
        )
        throw primary
    assert(observed eq primary)
    assertEquals(released, 2)
    assertEquals(observed.getSuppressed.toSeq, Seq(cleanup))

  test("camera foreach closes a transformed frame when the next read fails"):
    val source = camera(new FailingBatchCapture)
    var pixels: Option[Mat] = None
    try
      intercept[CvError.NativeCall]:
        source.foreach()(image => pixels = Some(image.gray.mat))
      assertEquals(pixels.get.dataAddr(), 0L)
    finally
      pixels.foreach(_.release())
      source.close()

  test("camera taking owns transformed descendants after its callback returns"):
    val source = camera(new FailingBatchCapture)
    var pixels: Option[Mat] = None
    try
      val width = source.taking(1): images =>
        val next = images.head.gray
        pixels = Some(next.mat)
        next.width
      assertEquals(width, 8)
      assertEquals(pixels.get.dataAddr(), 0L)
    finally
      pixels.foreach(_.release())
      source.close()

  test("successful copied batches transfer their buffers to the caller"):
    val capture = new FailingBatchCapture
    try
      val batch = Video.framesCopied(capture)(_.take(1).toList)
      try assertEquals(batch.head.get.rows(), 8)
      finally batch.foreach(_.release())
    finally capture.release()

  test("a frame-source cleanup failure is suppressed on the callback failure"):
    val primary = IllegalArgumentException("callback")
    val cleanup = RuntimeException("restore mode")
    val capture = new VideoCapture:
      override def isOpened(): Boolean = true
      override def getExceptionMode(): Boolean = true
      override def setExceptionMode(enabled: Boolean): Unit = if enabled then throw cleanup
    try
      val observed = intercept[IllegalArgumentException](Video.frames(capture)(_ => throw primary))
      assert(observed eq primary)
      assertEquals(observed.getSuppressed.toSeq, Seq(cleanup))
    finally capture.release()

  test("fatal cleanup retains Using precedence instead of being swallowed"):
    val primary = IllegalArgumentException("body")
    val fatal = LinkageError("cleanup")
    val handle = Managed("value")(using _ => throw fatal)
    var observed: Throwable | Null = null
    try handle.use(_ => throw primary)
    catch case error: Throwable => observed = error
    assert(observed eq fatal)
    assertEquals(fatal.getSuppressed.toSeq, Seq(primary))
    assert(handle.isReleased)

  test("Managed.use preserves a body failure and suppresses a cleanup failure"):
    val primary = IllegalArgumentException("body")
    val cleanup = RuntimeException("cleanup")
    given Releasable[String] = _ => throw cleanup
    val handle = Managed("value")
    val observed = intercept[IllegalArgumentException](handle.use(_ => throw primary))
    assert(observed eq primary)
    assertEquals(observed.getSuppressed.toSeq, Seq(cleanup))
    assert(handle.isReleased)

  test("produce releases the destination when fill throws and keeps that failure"):
    val primary = IllegalArgumentException("fill")
    val held = new java.util.concurrent.atomic.AtomicReference[Mat]
    val observed = intercept[IllegalArgumentException]:
      Mats.produce("ownership"): mat =>
        held.set(mat)
        throw primary
    val mat = Option(held.get).getOrElse(fail("fill did not run"))
    assert(observed eq primary)
    assertEquals(observed.getSuppressed.toSeq, Seq.empty)
    assertEquals(mat.dataAddr(), 0L)

  test("fillNative releases the allocated Mat when the copy throws and keeps that failure"):
    val primary = IllegalArgumentException("copy")
    val target = org.opencv.core.MatOfInt()
    val observed = intercept[IllegalArgumentException]:
      Mats.fillNative(target): m =>
        m.fromArray(1, 2, 3)
        throw primary
    assert(observed eq primary)
    assertEquals(target.dataAddr(), 0L)

  test("fillNative hands back the same Mat, filled, on success"):
    val target = org.opencv.core.MatOfInt()
    val filled = Mats.fillNative(target)(_.fromArray(4, 5))
    try
      assert(filled eq target)
      assertEquals(filled.toArray.toSeq, Seq(4, 5))
    finally filled.release()

  test("preferFailure suppresses an ordinary release failure on the fill failure"):
    val primary = IllegalArgumentException("fill")
    val cleanup = RuntimeException("release")
    val observed = prefer(primary, cleanup)
    assert(observed eq primary)
    assertEquals(observed.getSuppressed.toSeq, Seq(cleanup))
    val same = prefer(primary, primary)
    assert(same eq primary)
    assertEquals(primary.getSuppressed.toSeq, Seq(cleanup))

  test("preferFailure lets a LinkageError release replace an interrupted fill"):
    val fill = new InterruptedException("fill")
    val link = new LinkageError("release")
    val observed = prefer(fill, link)
    assert(observed eq link)
    assertEquals(link.getSuppressed.toSeq, Seq(fill))

  test("preferFailure lets a virtual-machine release replace a LinkageError fill"):
    val fill = new LinkageError("fill")
    val release = new OutOfMemoryError("release")
    val observed = prefer(fill, release)
    assert(observed eq release)
    assertEquals(release.getSuppressed.toSeq, Seq(fill))

  test("preferFailure lets a control-flow release replace an ordinary fill"):
    final class ProbeControl extends ControlThrowable
    val fill = new RuntimeException("fill")
    val control = new ProbeControl
    val observed = prefer(fill, control)
    assert(observed eq control)
    // Suppression is disabled on ControlThrowable, so Using discards the lesser failure instead of attaching it.
    assertEquals(control.getSuppressed.toSeq, Seq.empty)
    assertEquals(fill.getSuppressed.toSeq, Seq.empty)

  test("releasingOnFailure leaves the result unreleased on success"):
    var releases = 0
    val result = Cleanup.releasingOnFailure(releases += 1)("owned")
    assertEquals(result, "owned")
    assertEquals(releases, 0)

  test("releasingOnFailure releases once and rethrows the body failure"):
    val failure = IllegalStateException("body")
    var releases = 0
    val observed = intercept[IllegalStateException]:
      Cleanup.releasingOnFailure(releases += 1)(throw failure)
    assert(observed eq failure)
    assertEquals(releases, 1)
    assertEquals(observed.getSuppressed.toSeq, Seq.empty)

  test("releasingOnFailure suppresses a throwing release on the body failure"):
    val body = IllegalArgumentException("body")
    val cleanup = IllegalStateException("release")
    var releases = 0
    val observed = intercept[IllegalArgumentException]:
      Cleanup.releasingOnFailure {
        releases += 1
        throw cleanup
      }(throw body)
    assert(observed eq body)
    assertEquals(releases, 1)
    assertEquals(body.getSuppressed.toSeq, Seq(cleanup))

  test("releaseEach releases every item even when one throws, and returns the ranked failure"):
    val released = scala.collection.mutable.ArrayBuffer.empty[Int]
    val ordinary = IllegalStateException("release 1")
    val linkage = LinkageError("release 3")
    val winner = Cleanup.releaseEach(Seq(0, 1, 2, 3, 4)): i =>
      released += i
      if i == 1 then throw ordinary
      if i == 3 then throw linkage
    assertEquals(released.toSeq, Seq(0, 1, 2, 3, 4))
    assert(winner.exists(_ eq linkage), s"winner $winner")
    assertEquals(linkage.getSuppressed.toSeq, Seq(ordinary))

  test("releaseEach keeps an in-flight primary over an ordinary release failure"):
    val primary = IllegalArgumentException("body")
    val cleanup = IllegalStateException("release")
    val winner = Cleanup.releaseEach(Seq(()), Some(primary))(_ => throw cleanup)
    assert(winner.exists(_ eq primary), s"winner $winner")
    assertEquals(primary.getSuppressed.toSeq, Seq(cleanup))

  test("releaseEach answers None when nothing failed, and releaseAll throws the ranked failure"):
    assertEquals(Cleanup.releaseEach(Seq(1, 2))(_ => ()), None)
    val failure = IllegalStateException("release")
    var attempts = 0
    val observed = intercept[IllegalStateException]:
      Cleanup.releaseAll(Seq(1, 2)): _ =>
        attempts += 1
        throw failure
    assert(observed eq failure)
    assertEquals(attempts, 2)

  test("releasingAfter releases once after a successful body and returns its result"):
    var releases = 0
    assertEquals(Cleanup.releasingAfter(releases += 1)(42), 42)
    assertEquals(releases, 1)

  test("releasingAfter suppresses a release failure onto the body failure, releasing once"):
    val body = IllegalArgumentException("body")
    val cleanup = IllegalStateException("release")
    var releases = 0
    val observed = intercept[IllegalArgumentException]:
      Cleanup.releasingAfter {
        releases += 1
        throw cleanup
      }(throw body)
    assert(observed eq body)
    assertEquals(releases, 1)
    assertEquals(body.getSuppressed.toSeq, Seq(cleanup))

  test("releasingAfter throws the release failure after a successful body"):
    val cleanup = IllegalStateException("release")
    val observed = intercept[IllegalStateException]:
      Cleanup.releasingAfter(throw cleanup)(42)
    assert(observed eq cleanup)

  test("releasingUnlessRight leaves a Right to its new owner without releasing"):
    var releases = 0
    assertEquals(Cleanup.releasingUnlessRight(releases += 1)(Right(7)), Right(7))
    assertEquals(releases, 0)

  test("releasingUnlessRight releases once on a Left and returns that same Left"):
    var releases = 0
    val left = Left("refused")
    val outcome = Cleanup.releasingUnlessRight(releases += 1)(left)
    assert(outcome eq left)
    assertEquals(releases, 1)

  test("releasingUnlessRight releases once on a throw and rethrows the same failure"):
    val body = IllegalStateException("body")
    var releases = 0
    val observed = intercept[IllegalStateException]:
      Cleanup.releasingUnlessRight[String, Int](releases += 1)(throw body)
    assert(observed eq body)
    assertEquals(releases, 1)

  test("releasingUnlessRight keeps the body failure when the release throws too"):
    val body = IllegalArgumentException("body")
    val cleanup = IllegalStateException("release")
    val observed = intercept[IllegalArgumentException]:
      Cleanup.releasingUnlessRight[String, Int](throw cleanup)(throw body)
    assert(observed eq body)
    assertEquals(body.getSuppressed.toSeq, Seq(cleanup))

  test("releasingEachAfter releases every item after a successful body"):
    val released = scala.collection.mutable.ArrayBuffer.empty[Int]
    assertEquals(Cleanup.releasingEachAfter(Seq(1, 2, 3))(released += _)("done"), "done")
    assertEquals(released.toSeq, Seq(1, 2, 3))

  test("releasingEachAfter releases every item on a body failure, suppressing a release failure on it"):
    val body = IllegalArgumentException("body")
    val cleanup = IllegalStateException("release 2")
    val released = scala.collection.mutable.ArrayBuffer.empty[Int]
    val observed = intercept[IllegalArgumentException]:
      Cleanup.releasingEachAfter(Seq(1, 2, 3)) { i =>
        released += i
        if i == 2 then throw cleanup
      }(throw body)
    assert(observed eq body)
    assertEquals(released.toSeq, Seq(1, 2, 3))
    assertEquals(body.getSuppressed.toSeq, Seq(cleanup))

  test("releasingEachAfter propagates a release failure after a successful body"):
    val cleanup = IllegalStateException("release")
    val released = scala.collection.mutable.ArrayBuffer.empty[Int]
    val observed = intercept[IllegalStateException]:
      Cleanup.releasingEachAfter(Seq(1, 2)) { i =>
        released += i
        if i == 1 then throw cleanup
      }("done")
    assert(observed eq cleanup)
    assertEquals(released.toSeq, Seq(1, 2))

  test("rethrowAfterRelease keeps the fill failure when release throws"):
    val primary = IllegalArgumentException("fill")
    val cleanup = RuntimeException("release")
    val released = new java.util.concurrent.atomic.AtomicBoolean
    val observed = intercept[IllegalArgumentException]:
      rethrow(primary):
        released.set(true)
        throw cleanup
    assert(released.get)
    assert(observed eq primary)
    assertEquals(observed.getSuppressed.toSeq, Seq(cleanup))

  test("rethrowAfterRelease lets a fatal release replace the fill failure"):
    val primary = IllegalArgumentException("fill")
    val fatal = new LinkageError("release")
    val observed =
      try rethrow(primary)(throw fatal)
      catch case error: LinkageError => error
    assert(observed eq fatal)
    assertEquals(fatal.getSuppressed.toSeq, Seq(primary))

  test("Scoped.using cannot turn a programmer failure into a cleanup Left"):
    val primary = IllegalArgumentException("body")
    val cleanup = CvError.NativesMissing("cleanup")
    val resource = new AutoCloseable:
      def close(): Unit = throw cleanup
    val observed = intercept[IllegalArgumentException]:
      Scoped.using(Right(resource), "test")(_ => throw primary)
    assert(observed eq primary)
    assertEquals(observed.getSuppressed.toSeq, Seq(cleanup))

  test("pipe preserves a body failure when release fails"):
    val primary = IllegalArgumentException("body")
    val cleanup = RuntimeException("cleanup")
    val raw = Image.blank(2, 2).managed
    val handle = Managed(raw.take())(using
      m =>
        m.release(); throw cleanup
    )
    val observed = intercept[IllegalArgumentException](handle.pipe(_ => throw primary))
    assert(observed eq primary)
    assertEquals(observed.getSuppressed.toSeq, Seq(cleanup))

  test("reading owns a transformed successor when the callback returns plain data"):
    val png = Files.createTempFile("scalacv-scope-", ".png")
    var successor: Option[Image] = None
    try
      assertEquals(Image.blank(8, 8).write(png.toString), Right(()))
      val result = Image.reading(png.toString): image =>
        val next = image.gray
        successor = Some(next)
        next.width
      assertEquals(result, Right(8))
      val retained = successor.get
      intercept[IllegalStateException](retained.width)
    finally
      successor.foreach(_.close())
      Files.deleteIfExists(png): Unit

  private def prefer(primary: Throwable, secondary: Throwable): Throwable =
    Cleanup.preferFailure(primary, secondary)

  private def rethrow(primary: Throwable)(release: => Unit): Nothing =
    Cleanup.rethrowAfterRelease(primary)(release)
