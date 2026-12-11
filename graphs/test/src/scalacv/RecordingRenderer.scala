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
  * The record is read-only to tests; a test that needs a fresh record renders into a new recorder.
  */
final class RecordingRenderer(glyphWidth: Double, lineHeight: Double) extends Renderer:
  import RecordingRenderer.Recorded

  val textMeasurer: TextMeasurer = LinearMeasurer(glyphWidth, lineHeight)

  private val recorded = ArrayBuffer.empty[Recorded]

  /** Every draw call so far, in painter order. */
  def commands: IndexedSeq[Recorded] = recorded.toIndexedSeq

  /** The primitives of [[commands]], without their styles. */
  def primitives: IndexedSeq[RenderPrimitive] = commands.map(_.primitive)

  protected def draw(primitive: RenderPrimitive, style: PictureStyle): Unit =
    recorded += Recorded(primitive, style): Unit

object RecordingRenderer:

  /** One draw call: the primitive and the style it was resolved to. */
  final case class Recorded(primitive: RenderPrimitive, style: PictureStyle)
