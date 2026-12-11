package scalacv

import scalacv.vision.*

/** Video-conferencing background effects, headless. The person mask here is synthetic; in a real call it
  * comes from a selfie-segmentation ONNX model via `Segmenter.decodeMask`, or a green-screen `inRange` key.
  */
@main def conferenceDemo(): Unit =
  OpenCv.load()

  val widthPx = 320
  val heightPx = 240
  val person = Point(widthPx / 2, heightPx / 2)
  val personRadiusPx = 70

  Managed.scope: own =>
    val frame = own(
      Image
        .blank(widthPx, heightPx, Scalar(120, 80, 40))
        .drawCircle(person, personRadiusPx, Scalar(180, 200, 220), Thickness.Filled)
    )
    val mask = own(
      Image
        .blank(widthPx, heightPx, Scalar.Black, channels = 1)
        .drawCircle(person, personRadiusPx, Scalar.White, Thickness.Filled)
    )
    val background = own(Image.blank(widthPx, heightPx, Scalar(10, 90, 10)))
    frame.copy
      .blurBackground(mask, strength = 15)
      .bytes(".png")
      .map(b => println(s"blurred background:   ${b.length} bytes"))
      .getOrThrow
    frame.copy
      .replaceBackground(mask, background)
      .bytes(".png")
      .map(b => println(s"virtual background:   ${b.length} bytes"))
      .getOrThrow
    println("OK")
