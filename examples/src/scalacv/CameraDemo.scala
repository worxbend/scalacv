package scalacv

import java.nio.file.Files

import scala.util.Using

/** The high-level [[Camera]] / [[Recorder]] API end to end, headless: synthesise a short clip, then read it
  * back and pipe every frame through an edge transform into a new video. A real webcam is the same code with
  * `Camera.using(0)` in place of `Camera.usingFile(clip)`.
  */
@main def cameraDemo(): Unit =
  OpenCv.load()

  val width = 160
  val height = 120
  val fps = 15
  val frameCount = 15
  val dir = Files.createTempDirectory("scalacv-camera-demo")
  val clipPath = dir.resolve("clip.avi")
  val edgesPath = dir.resolve("edges.avi")
  val clip = clipPath.toString
  val edges = edgesPath.toString

  Cleanup.releasingAfter(Cleanup.releaseAll(Seq(clipPath, edgesPath, dir))(Files.deleteIfExists(_): Unit)):
    // 1. Record 15 synthetic frames (a circle sweeping across the frame) with the built-in MJPG codec. A failed
    //    write throws inside `Recorder.using`, which folds it into the `Left` that skips step 2.
    val recorded =
      Recorder.using(clip, Size(width, height), fps = fps, codec = Codec.Mjpg): rec =>
        for i <- 0 until frameCount do
          val frame = Image
            .blank(width, height, Scalar(30, 30, 30))
            .drawCircle(Point(20 + i * 8, height / 2), 18, Scalar.White, Thickness.Filled)
          Using.resource(frame)(f => rec.write(f).fold(throw _, identity))

    // 2. Read it back and pipe each frame through an edge transform into a second clip.
    val written = recorded.flatMap: _ =>
      Camera
        .usingFile(clip)(
          _.recordTo(edges, codec = Codec.Mjpg)(_.gray.canny(60, 180).convert(ColorConversion.GrayToBgr))
        )
        .flatten

    written match
      case Right(n) => println(s"OK: wrote $n edge frames to $edges")
      case Left(err) => println(s"pipeline failed: ${err.getMessage}")
