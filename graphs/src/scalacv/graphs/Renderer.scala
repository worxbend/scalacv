package scalacv.graphs

import scala.annotation.tailrec

import scalacv.*

/** Backend-neutral drawing commands in image coordinates. Transforms have already been applied; text stays
  * axis-aligned at its transformed baseline anchor, as in the original Picture API.
  *
  * New cases may be added in a minor release; custom [[Renderer]] implementations must include a fallback
  * case.
  */
enum RenderPrimitive:

  /** A circle around `center`; `radius` is already scaled by the scene transform. */
  case Circle(center: Point, radius: Double)

  /** A path through `points`, joined back to the first point when `closed`. Only a closed path fills. */
  case Path(points: Seq[Point], closed: Boolean)

  /** `text` drawn axis-aligned, with `at` as the left end of its baseline. */
  case Text(text: String, at: Point)

/** A destination-bound renderer. Implement [[draw]] for a raster, an SVG sink, or a command recorder; the
  * library supplies scene traversal, transform composition and contextual style resolution. The
  * implementation owns its destination's lifetime. No native type or flag is required by this contract.
  *
  * An open trait that consumers may implement: within a minor line a new member added to it always carries a
  * default implementation, so an existing implementation keeps compiling.
  */
trait Renderer:

  /** The text metrics this backend lays text out with; [[layout]] measures through it. */
  def textMeasurer: TextMeasurer

  /** Layout with this backend's own text metrics. */
  final def layout: PictureLayout = new PictureLayout(textMeasurer)

  /** Draw in painter's order: bottom before top.
    *
    * @throws IllegalArgumentException
    *   if a transform maps a coordinate, radius or text scale to a non-finite value, or a text scale is
    *   negative. Anything [[draw]] throws propagates unchanged, and the primitives after it are not drawn.
    */
  final def render(picture: Picture): Unit = PictureTraversal.foreach(picture)(draw)

  /** Draws one resolved primitive. Called once per primitive in painter's order, bottom first. Its points are
    * already in image space, and `style.fontScale` already includes the transform's scale. A throw propagates
    * out of [[render]].
    */
  protected def draw(primitive: RenderPrimitive, style: PictureStyle): Unit

private[graphs] object PictureTraversal:
  def foreach(picture: Picture)(draw: (RenderPrimitive, PictureStyle) => Unit): Unit =
    foldLeft(picture)(())((_, primitive, style) => draw(primitive, style))

  /** Folds `f` over the resolved primitives in painter's order, bottom first. Iterative over an explicit
    * stack, so deeply nested pictures cannot overflow the call stack.
    */
  def foldLeft[B](picture: Picture)(z: B)(f: (B, RenderPrimitive, PictureStyle) => B): B =
    @tailrec def loop(pending: List[(Picture, Affine, PictureStyle)], acc: B): B =
      pending match
        case Nil => acc
        case (current, tf, style) :: rest =>
          current match
            case Picture.Empty => loop(rest, acc)
            case Picture.Over(top, bottom) => loop((bottom, tf, style) :: (top, tf, style) :: rest, acc)
            case Picture.Styled(child, patch) => loop((child, tf, patch(style)) :: rest, acc)
            case Picture.Transformed(child, affine) => loop((child, tf.compose(affine), style) :: rest, acc)
            case Picture.Leaf(prim) =>
              val (primitive, resolved) = resolve(prim, tf, style)
              loop(rest, f(acc, primitive, resolved))
    loop(List((picture, Affine.identity, PictureStyle())), z)

  private def resolve(prim: Picture.Prim, tf: Affine, style: PictureStyle): (RenderPrimitive, PictureStyle) =
    import Picture.Prim.*
    prim match
      case Circle(center, radius) =>
        val r = radius * tf.scaleFactor
        require(r.isFinite, s"transformed radius must be finite, got $r")
        (RenderPrimitive.Circle(tf(center), r), style)
      case Quad(rect) =>
        val corners = Seq(
          Point(rect.x.toDouble, rect.y.toDouble),
          Point(rect.x.toDouble + rect.width, rect.y.toDouble),
          Point(rect.x.toDouble + rect.width, rect.y.toDouble + rect.height),
          Point(rect.x.toDouble, rect.y.toDouble + rect.height)
        ).map(tf.apply)
        (RenderPrimitive.Path(corners, closed = true), style)
      case Path(points, closed) => (RenderPrimitive.Path(points.map(tf.apply), closed), style)
      case Text(text, at) =>
        require(
          Rejected.isNonNegativeFinite(style.fontScale),
          s"text scale must be finite and non-negative, got ${style.fontScale}"
        )
        val scale = style.fontScale * tf.scaleFactor
        require(
          Rejected.isNonNegativeFinite(scale),
          s"text scale must be finite and non-negative, got $scale"
        )
        (RenderPrimitive.Text(text, tf(at)), style.copy(fontScale = scale))
