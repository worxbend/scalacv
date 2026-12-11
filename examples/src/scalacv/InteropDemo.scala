package scalacv

import java.awt.image.BufferedImage

import scala.util.Using

import scalacv.graphs.*
import scalacv.vision.*

/** Ecosystem interop, headless: round-trip an image through java.awt BufferedImage (the same conversion that
  * makes scalacv images display automatically in an Almond notebook), and show the Models downloader specs.
  */
@main def interopDemo(): Unit =
  OpenCv.load()

  // Draw something, hand it to AWT, and bring it back — pixels intact.
  val bi: BufferedImage = Using.resource(
    Picture
      .star(Point(60, 60), points = 5, outer = 45, inner = 20)
      .fillColor(Color.Orange)
      .noStroke
      .render(120, 120, Color.DarkGray)
  )(_.toBufferedImage)
  println(s"as BufferedImage: ${bi.getWidth}x${bi.getHeight}, type ${bi.getType}")

  Using.resource(Image.fromBufferedImage(bi)): back =>
    println(s"back to Image: ${back.width}x${back.height}, ${back.channels} channels")

  // The model specs live next to their detectors; Models.fetch downloads any of them.
  for spec <- Seq(FaceDetect.modelSpec, FaceRecognizer.modelSpec) do
    val checksum = if spec.sha256.isDefined then "pinned" else "none"
    println(s"${spec.fileName}: ${spec.urls.size} mirror(s), checksum $checksum")
  println("OK")
