package scalacv

import java.nio.file.{FileSystems, Files}

import scala.util.Using

import scalacv.TestEither.leftOrFail
import scalacv.graphs.*

/** Data-visualisation charts and animation, on top of the Picture layer. */
class VizTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private def paintedPixels(img: Image, channel: Int, min: Double): Int =
    Pixels.count(img)((x, y) => Pixels.px(img, x, y)(channel) > min)

  test("a bar chart paints bars"):
    val img = Chart.bars(Seq(1.0, 3.0, 2.0, 5.0), 120, 80, Color.Blue).render(120, 80, Color.Black)
    try assert(paintedPixels(img, channel = 0, min = 100) > 50, "the bars should paint blue pixels")
    finally img.close()

  test("a line chart paints a connected line"):
    val img = Chart
      .line(Seq(1.0, 4.0, 2.0, 5.0, 3.0), 160, 80, Color.Green, strokeWidth = 2)
      .render(160, 80, Color.Black)
    try assert(paintedPixels(img, channel = 1, min = 100) > 30, "the line should paint green pixels")
    finally img.close()

  test("a scatter plot paints markers"):
    val data = Seq((0.0, 0.0), (1.0, 2.0), (2.0, 1.0), (3.0, 3.0))
    val img = Chart.scatter(data, 100, 100, Color.Red, radius = 4).render(100, 100, Color.Black)
    try assert(paintedPixels(img, channel = 2, min = 100) > 20, "the scatter should paint red markers")
    finally img.close()

  test("empty data yields the empty picture"):
    val img = Chart.bars(Seq.empty, 100, 100).render(100, 100, Color.Black)
    try assertEquals(paintedPixels(img, channel = 0, min = 100), 0)
    finally img.close()

  test("a non-positive chart box is a precondition violation, not a degenerate picture"):
    intercept[IllegalArgumentException](Chart.bars(Seq(1.0, 2.0), 0, 80))
    intercept[IllegalArgumentException](Chart.line(Seq(1.0, 2.0), 100, -5))
    intercept[IllegalArgumentException](Chart.scatter(Seq((1.0, 2.0)), -1, 100))
    intercept[IllegalArgumentException](Chart.area(Seq(1.0, 2.0), 100, 0))
    intercept[IllegalArgumentException](Chart.pie(Seq(1.0, 2.0), 100, -1))
    intercept[IllegalArgumentException](Chart.histogram(Seq(1.0, 2.0), bins = 4, width = 0, height = 50))

  test("animation records a frame per step to a video"):
    TempDirs.withTempFile("scalacv-anim-", ".avi"): out =>
      val written =
        Animation.record(out.toString, frames = 5, width = 64, height = 48, fps = 10, codec = Codec.Mjpg) { i =>
          Picture.circle(Point(32, 24), 5 + i.toDouble).fillColor(Color.White).noStroke
        }
      assertEquals(written, Right(5L))
      assert(Files.size(out) > 0, "the animation file should not be empty")

  test("animation records and encodes a GIF through a java.nio.file.Path"):
    TempDirs.withTempDirectory("scalacv-anim-path-"): dir =>
      def growing(i: Int): Picture =
        Picture.circle(Point(32, 24), 5 + i.toDouble).fillColor(Color.White).noStroke
      val video = dir.resolve("clip.avi")
      assertEquals(Animation.record(video, 3, 64, 48)(growing), Right(3L))
      assert(Files.size(video) > 0, "the Path-recorded video should not be empty")
      val gif = dir.resolve("clip.gif")
      assertEquals(Animation.gif(gif, 3, 64, 48, 10, Color.Black, false)(i => growing(i)), Right(3L))
      assert(Files.size(gif) > 0, "the Path-encoded GIF should not be empty")

  test(
    "animation record and gif reject non-default filesystem Paths without touching or deleting host files"
  ):
    TempDirs.withTempDirectory("scalacv-anim-zip-"): dir =>
      val hostAvi = dir.resolve("existing.avi")
      val hostGif = dir.resolve("existing.gif")
      val hostMissing = dir.resolve("should-not-exist.avi")
      val aviSentinel = Array[Byte](1, 2, 3, 4)
      val gifSentinel = Array[Byte](5, 6, 7, 8)
      Files.write(hostAvi, aviSentinel)
      Files.write(hostGif, gifSentinel)
      val zip = dir.resolve("archive.zip")

      def assertEncodeFailed(err: CvError, expectedPath: String)(using munit.Location): Unit =
        err match
          case CvError.EncodeFailed(path, details) =>
            assertEquals(path, expectedPath)
            assert(details.contains("jar"), s"expected provider scheme in details: $details")
          case other => fail(s"expected EncodeFailed, got $other", other)

      Using.resource(FileSystems.newFileSystem(zip, java.util.Map.of("create", "true"))): zipFs =>
        val shadowedAvi = zipFs.getPath(hostAvi.toString)
        val shadowedGif = zipFs.getPath(hostGif.toString)
        val shadowedMissing = zipFs.getPath(hostMissing.toString)
        var rendered = false
        val renderFrame: Int => Picture = _ =>
          rendered = true
          Picture.empty

        for frames <- Seq(0, 2) do
          assertEncodeFailed(
            Animation.record(shadowedAvi, frames, 64, 48)(renderFrame).leftOrFail,
            shadowedAvi.toString
          )
          assertEncodeFailed(
            Animation
              .record(shadowedAvi, frames, 64, 48, 10.0, Color.Black, Codec.Mjpg)(renderFrame)
              .leftOrFail,
            shadowedAvi.toString
          )
          assertEncodeFailed(
            Animation.record(shadowedMissing, frames, 64, 48)(renderFrame).leftOrFail,
            shadowedMissing.toString
          )
          assertEncodeFailed(
            Animation.gif(shadowedGif, frames, 64, 48)(renderFrame).leftOrFail,
            shadowedGif.toString
          )
          assertEncodeFailed(
            Animation.gif(shadowedGif, frames, 64, 48, 10.0, Color.Black, false)(renderFrame).leftOrFail,
            shadowedGif.toString
          )
        assert(!rendered, "frame callback must not run on non-default Path")

        // Parameter preconditions still fire before filesystem validation.
        intercept[IllegalArgumentException](Animation.record(shadowedAvi, -1, 64, 48)(renderFrame))
        intercept[IllegalArgumentException](
          Animation.record(shadowedAvi, -1, 64, 48, 10.0, Color.Black, Codec.Mjpg)(renderFrame)
        )
        intercept[IllegalArgumentException](Animation.gif(shadowedGif, -1, 64, 48)(renderFrame))
        intercept[IllegalArgumentException](
          Animation.gif(shadowedGif, 1, 64, 48, 0.0, Color.Black, false)(renderFrame)
        )

      assertEquals(Files.readAllBytes(hostAvi).toSeq, aviSentinel.toSeq)
      assertEquals(Files.readAllBytes(hostGif).toSeq, gifSentinel.toSeq)
      assert(!Files.exists(hostMissing), "non-default Path must not create host file")

  test("animation frames yields owned images"):
    val images =
      Animation.frames(3, 40, 40)(i => Picture.marker(Point(20, 20), Color.White, radius = 2 + i)).toList
    Cleanup.releasingEachAfter(images)(_.close()):
      assertEquals(images.size, 3)
      images.foreach(img => assertEquals((img.width, img.height, img.channels), (40, 40, 3)))
      assertEquals(images.map(_.mat.dataAddr()).distinct.size, 3, "each frame must own its own buffer")
      val painted = images.map(paintedPixels(_, channel = 0, min = 100))
      assert(
        painted == painted.sorted && painted.distinct.size == 3,
        s"the marker should grow per frame: $painted"
      )
      images.head.close()
      assertEquals(
        images.tail.map(paintedPixels(_, channel = 0, min = 100)),
        painted.tail,
        "closing one frame freed another"
      )
      intercept[IllegalStateException](images.head.mat)
