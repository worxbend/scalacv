package scalacv

import scala.collection.mutable.ArrayBuffer

import scalacv.graphs.*

/** Fixed-pitch text metrics: every glyph is `glyphWidth` wide and every line `lineHeight` tall, both times
  * `scale`, with a baseline of 2. Lets layout tests assert exact geometry without loading OpenCV.
  */
final class LinearMeasurer(glyphWidth: Double, lineHeight: Double) extends TextMeasurer:
  def measure(text: String, font: Font, scale: Double): TextMetrics =
    TextMetrics(Size(text.length * glyphWidth * scale, lineHeight * scale), 2)

/** A [[Renderer]] that draws nothing and records each primitive, with its resolved style, in painter order.
  */
final class RecordingRenderer(glyphWidth: Double, lineHeight: Double) extends Renderer:
  val textMeasurer: TextMeasurer = LinearMeasurer(glyphWidth, lineHeight)

  val commands: ArrayBuffer[(RenderPrimitive, PictureStyle)] = ArrayBuffer.empty

  protected def draw(primitive: RenderPrimitive, style: PictureStyle): Unit =
    commands += ((primitive, style)): Unit
