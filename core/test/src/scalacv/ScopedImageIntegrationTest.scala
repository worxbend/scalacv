package scalacv

import scala.util.Using

import org.opencv.core.Mat

import scalacv.TestEither.orFail
import scalacv.graphs.*
import scalacv.vision.*

/** Scope ownership must survive consuming extensions in optional modules. */
class ScopedImageIntegrationTest extends munit.FunSuite:
  override def beforeAll(): Unit = OpenCv.load()

  private def withInput[A](use: String => A): A =
    TempDirs.withTempFile("scalacv-scope-integration", ".png"): path =>
      assertEquals(Image.blank(8, 8, Scalar.White).write(path.toString), Right(()))
      use(path.toString)

  test("reading releases the successor of the vision background blur extension"):
    withInput: path =>
      Using.resource(Image.blank(8, 8, Scalar.White, channels = 1)): mask =>
        var observed = Option.empty[Mat]
        Cleanup.releasingAfter(observed.foreach(_.release())):
          val result = Image.reading(path): image =>
            val blurred = image.blurBackground(mask, strength = 1, feather = 0)
            observed = Some(blurred.mat)
            blurred.width
          assertEquals(result, Right(8))
          assertEquals(observed.orFail("the transformed successor's pixels").dataAddr(), 0L)
          assertEquals(mask.width, 8, "a borrowed mask must stay alive")

  test("reading releases replacement output but not borrowed background and mask"):
    withInput: path =>
      var observed = Option.empty[Mat]
      try
        Using
          .Manager: use =>
            val mask = use(Image.blank(8, 8, Scalar.White, channels = 1))
            val background = use(Image.blank(8, 8, Scalar.Black))
            val result = Image.reading(path): image =>
              val replaced = image.replaceBackground(mask, background, feather = 0)
              observed = Some(replaced.mat)
              replaced.height
            assertEquals(result, Right(8))
            assertEquals(observed.orFail("the transformed successor's pixels").dataAddr(), 0L)
            assertEquals(mask.width, 8)
            assertEquals(background.width, 8)
          .get
      finally observed.foreach(_.release())

  test("reading follows graphics paint ownership into a later image transform"):
    withInput: path =>
      var observed = Option.empty[Mat]
      try
        val result = Image.reading(path): image =>
          val gray = image.draw(Picture.circle(Point(4, 4), 2)).gray
          observed = Some(gray.mat)
          gray.width
        assertEquals(result, Right(8))
        assertEquals(observed.orFail("the transformed successor's pixels").dataAddr(), 0L)
      finally observed.foreach(_.release())

  test("animation closes a transformed canvas when its callback fails"):
    var observed = Option.empty[Mat]
    val failure = IllegalArgumentException("callback failed")
    try
      val thrown = intercept[IllegalArgumentException]:
        Animation.foreach(1, 8, 8)(_ => Picture.empty): canvas =>
          val gray = canvas.gray
          observed = Some(gray.mat)
          throw failure
      assert(thrown eq failure)
      assertEquals(observed.orFail("the transformed successor's pixels").dataAddr(), 0L)
    finally observed.foreach(_.release())
