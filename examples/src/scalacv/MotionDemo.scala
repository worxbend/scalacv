package scalacv

import scala.util.Using

import scalacv.vision.*

/** Motion detection over a stream of JPEG frames — the ESP32-CAM shape.
  *
  * Here the MJPEG stream is synthesised (a white square that sits still, then jumps at frame 5). A real
  * ESP32-CAM is either opened as a capture:
  * {{{
  * Camera.usingFile("http://esp32-cam.local:81/stream")(
  *   _.foreach(frame => if detector.detect(frame).moving then println("motion"))
  * )
  * }}}
  * or, as shown here, fed one raw JPEG at a time straight to `detector.detect(bytes)`.
  */
@main def motionDemo(): Unit =
  OpenCv.load()

  val frameCount = 10
  // The square sits still before this frame and jumps on it, so only the jump frame differs from its
  // predecessor and should read as motion.
  val jumpFrame = 5

  def jpegFrame(i: Int): Array[Byte] =
    val x = if i < jumpFrame then 20 else 90
    Image
      .blank(160, 120, Scalar(60, 60, 60))
      .drawRect(Rect(x, 40, 20, 20), Scalar.White, Thickness.Filled)
      .bytes(".jpg")
      .getOrThrow

  val stream = (0 until frameCount).map(jpegFrame)

  Using.resource(MotionDetector.frameDifference(minArea = 50)): detector =>
    for (jpeg, i) <- stream.zipWithIndex do
      detector.detect(jpeg) match
        case Right(m) if m.moving =>
          println(f"frame $i%2d: MOTION — ${m.regionCount} region(s), ${m.ratio * 100}%.1f%% of frame")
        case Right(_) => println(f"frame $i%2d: still")
        case Left(err) => println(f"frame $i%2d: ${err.getMessage}")
    println("OK")
