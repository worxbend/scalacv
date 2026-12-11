package scalacv.vision

import java.nio.file.Path

import org.opencv.core.{CvException, CvType, Mat}

import scalacv.*
import scalacv.TestEither.{leftOrFail, orFail}

/** The shared model loader that [[Cascades]], [[Dnn]], [[FaceDetect]] and [[FaceRecognizer]] converge on.
  *
  * The per-loader suites cover the happy and error paths end to end; this suite pins the loader's own
  * contract — the four-step guard in order — with `Mat` standing in for a native model handle, so the
  * null-return and validate-rejection paths are exercised directly rather than through a model file that
  * happens to trigger them.
  */
class ModelLoaderTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  /** Runs `body` against a small temp model file, deleting the file when `body` ends. */
  private def withTempModel[A](body: Path => A): A =
    TempDirs.withTempFile("scalacv-model-loader", ".onnx", Array[Byte](1, 2, 3))(body)

  test("a missing path is a Left naming the path, before any native call runs"):
    val path = "/no/such/scalacv-model.onnx"
    var nativeRan = false
    val result = internal.ModelLoader.loadNative[Mat](
      path,
      describe = s"creating a test model from '$path'",
      missingDetails = "no file here"
    ) { nativeRan = true; Mat() }
    assert(!nativeRan, "the native factory must not run when there is no file")
    result.leftOrFail match
      case e: CvError.LoadFailed =>
        assert(e.getMessage.contains(path), e.getMessage)
        assert(e.getMessage.contains("no file here"), e.getMessage)
      case other => fail(s"expected a LoadFailed, got $other", other)

  test("a factory that returns null is a Left, not a Right wrapping null"):
    // The quiet failure mode of the generated factory methods — the guard FaceRecognizer.load was missing
    // before the loaders converged on ModelLoader.
    withTempModel: f =>
      internal.ModelLoader
        .loadNative[Mat](
          f.toString,
          describe = "creating a test model",
          missingDetails = "no file here"
        )(null)
        .leftOrFail match
        case e: CvError.LoadFailed =>
          assert(e.getMessage.contains(f.toString), e.getMessage)
          assert(e.getMessage.contains("null"), e.getMessage)
        case other => fail(s"expected a LoadFailed, got $other", other)

  test("a handle validate rejects is released before the Left is returned"):
    // The handle is real even though the model is not — CascadeClassifier's silent-empty failure mode —
    // so the error path must free it, which is observable here through a recording Releasable.
    withTempModel: f =>
      var released = false
      val recording: Releasable[Mat] = m => { released = true; m.release() }
      internal.ModelLoader
        .loadNative[Mat](
          f.toString,
          describe = "creating a test model",
          missingDetails = "no file here",
          validate = m => Option.when(m.empty())("an empty Mat is not a model")
        )(Mat())(using recording)
        .leftOrFail match
        case e: CvError.LoadFailed =>
          assert(e.getMessage.contains("an empty Mat is not a model"), e.getMessage)
        case other => fail(s"expected a LoadFailed, got $other", other)
      assert(released, "a rejected handle must be released, not leaked")

  test("a good handle comes back Right and caller-owned"):
    withTempModel: f =>
      internal.ModelLoader
        .loadNative[Mat](
          f.toString,
          describe = "creating a test model",
          missingDetails = "no file here",
          validate = m => Option.when(m.empty())("an empty Mat is not a model")
        )(Mat(2, 2, CvType.CV_8UC1))
        .orFail
        .release()

  test("an unreadable file is a Left saying so, before any native call runs"):
    withTempModel: f =>
      val made = f.toFile.setReadable(false)
      assume(made && !f.toFile.canRead, "this user can still read the file (root, or no POSIX permissions)")
      var nativeRan = false
      val result = internal.ModelLoader.loadNative[Mat](
        f.toString,
        describe = "creating a test model",
        missingDetails = "no file here"
      ) { nativeRan = true; Mat() }
      assert(!nativeRan, "the native factory must not run when the file cannot be read")
      result.leftOrFail match
        case CvError.LoadFailed(resource, details) =>
          assertEquals(resource, f.toString)
          assert(details.contains("not readable"), details)
        case other => fail(s"expected a LoadFailed, got $other", other)

  test("a factory that throws a CvException is a NativeCall Left named by describe"):
    withTempModel: f =>
      val describe = "creating a test model"
      internal.ModelLoader
        .loadNative[Mat](
          f.toString,
          describe = describe,
          missingDetails = "no file here"
        )(throw CvException("native factory failed"))
        .leftOrFail match
        case CvError.NativeCall(operation, _: CvException) => assertEquals(operation, describe)
        case other => fail(s"expected a NativeCall, got $other", other)

  test("a validate that throws a programmer error propagates it unchanged and releases the handle"):
    withTempModel: f =>
      var released = false
      val recording: Releasable[Mat] = m => { released = true; m.release() }
      val failure = IllegalStateException("validator bug")
      val thrown = intercept[IllegalStateException]:
        internal.ModelLoader.loadNative[Mat](
          f.toString,
          describe = "creating a test model",
          missingDetails = "no file here",
          validate = _ => throw failure
        )(Mat())(using recording)
      assert(thrown eq failure, s"the validator's own exception should propagate, got $thrown")
      assert(released, "a handle whose validation threw must be released, not leaked")

  test("a validate that throws a CvException is a NativeCall Left and releases the handle"):
    withTempModel: f =>
      val handle = Mat(2, 2, CvType.CV_8UC1)
      var releases = 0
      val recording: Releasable[Mat] = m => { releases += 1; m.release() }
      val original = CvException("validation failed in OpenCV")
      internal.ModelLoader
        .loadNative[Mat](
          f.toString,
          describe = "validating a test model",
          missingDetails = "no file here",
          validate = _ => throw original
        )(handle)(using recording)
        .leftOrFail match
        case error: CvError.NativeCall =>
          assertEquals(error.operation, "validating a test model")
          assert(error.getCause eq original, "the native cause must remain available")
        case other => fail(s"expected a typed native error, got $other", other)
      assertEquals(releases, 1, "a handle whose native validation threw must be released exactly once")
      assert(handle.empty(), "the model buffer must be released before the Left is returned")
