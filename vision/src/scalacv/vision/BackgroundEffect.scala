package scalacv.vision

import org.opencv.core.{Core, CvType, Mat}
import org.opencv.dnn.Net
import org.opencv.imgproc.Imgproc

import scalacv.*

/** Video-conferencing background effects — blur or replace the background behind a person.
  *
  * The **compositing** here is scalacv's and needs no model: given a foreground `mask` (white over the
  * person, black over the background), it feathers the edge and alpha-blends. The **mask** is the part a
  * model produces — run a selfie-segmentation ONNX network through [[Dnn]] and turn its output into a mask
  * with [[Segmenter]], or bring any binary mask you already have (even a colour [[Image.inRange]] key for a
  * green screen).
  *
  * The effects are extension methods on [[Image]] (defined below) — `image.blurBackground(mask)` and
  * `image.replaceBackground(mask, bg)` — so they chain like any other transform; this object holds the shared
  * compositing they delegate to.
  */
object BackgroundEffect:

  private val AlphaBlendOp = "alphaBlend"
  private val BlurBackgroundOp = "blurBackground"
  private val ReplaceBackgroundOp = "replaceBackground"

  private def requireRgb8(role: String, mat: Mat): Unit =
    require(
      mat.`type`() == CvType.CV_8UC3,
      s"$role must be CV_8UC3, got ${CvType.typeToString(mat.`type`())}"
    )

  /** fg where `mask` is white, `bg` where black, feathered across the edge. `fg`, `bg` and `mask` are all
    * borrowed and must share the image size; `fg` and `bg` are `CV_8UC3`, `mask` is `CV_8UC1`. Returns a new
    * owned `CV_8UC3` Mat.
    */
  private def requireCompositeInputs(fg: Mat, mask: Mat, feather: Int, operation: String): Size =
    require(!fg.empty(), "the image cannot be empty")
    require(
      mask.rows == fg.rows && mask.cols == fg.cols,
      s"the mask (${mask.cols}x${mask.rows}) must match the image (${fg.cols}x${fg.rows})"
    )
    // The doc above promises a CV_8UC1 mask; a colour or float mask would get as far as the native
    // multiply/convert before failing with a raw CvException, so its shape is asserted up front.
    require(
      mask.depth() == CvType.CV_8U && mask.channels() == 1,
      s"the mask must be CV_8UC1, got ${CvType.typeToString(mask.`type`())}"
    )
    // Checked here rather than left to the float blend: a 16-bit image would convert, blend and saturate
    // back to 8-bit without complaint, and a grey or BGRA one dies on the 3-channel multiply.
    requireRgb8("the image", fg)
    require(feather >= 0, s"feather cannot be negative, got $feather")
    Preconditions.squareKernel(operation, feather, "feather")

  /** Builds the 3-channel float foreground alpha mask and its `1 - alpha` complement inside `own`. */
  private def buildAlphaMasks(
      own: Managed.Scope,
      mask: Mat,
      feather: Int,
      featherKernel: Size
  ): (Mat, Mat) =
    // A 1-channel float alpha in [0, 1] (feathered, or straight from the borrowed mask), widened to 3
    // channels; its complement 1 - alpha is then one scaled convertTo of the 3-channel alpha.
    val alpha1 = own(Mat())
    if feather > 0 then
      own.adopt(mask.gaussianBlur(featherKernel)).convertTo(alpha1, CvType.CV_32F, 1.0 / 255.0)
    else mask.convertTo(alpha1, CvType.CV_32F, 1.0 / 255.0)
    val alpha3 = own(Mat())
    Imgproc.cvtColor(alpha1, alpha3, Imgproc.COLOR_GRAY2BGR)
    val inv3 = own(Mat())
    alpha3.convertTo(inv3, CvType.CV_32F, -1.0, 1.0)
    (alpha3, inv3)

  private[vision] def alphaBlend(fg: Mat, bg: Mat, mask: Mat, feather: Int): Managed[Mat] =
    val featherKernel = requireCompositeInputs(fg, mask, feather, AlphaBlendOp)
    require(
      bg.rows == fg.rows && bg.cols == fg.cols,
      s"the background (${bg.cols}x${bg.rows}) must match the image (${fg.cols}x${fg.rows})"
    )
    requireRgb8("the background", bg)
    // One `orThrow` around the whole block rather than eight around the individual calls. Every step below
    // is part of one operation from a caller's point of view, and OpenCV's own message already quotes the
    // failing C++ expression; what it cannot say is which scalacv call it came from. A `CvError` raised
    // further in (by `Mats.produce` at the end) is a `CvError` already and passes through unchanged.
    Cv.orThrow(AlphaBlendOp):
      Managed.scopeProducing: own =>
        val (alpha3, inv3) = buildAlphaMasks(own, mask, feather, featherKernel)
        // fg*alpha + bg*(1-alpha), in float and in place, back to 8-bit.
        val fgF = own(Mat())
        fg.convertTo(fgF, CvType.CV_32F)
        val bgF = own(Mat())
        bg.convertTo(bgF, CvType.CV_32F)
        Core.multiply(fgF, alpha3, fgF)
        Core.multiply(bgF, inv3, bgF)
        Core.add(fgF, bgF, fgF)
        // The result escapes the scope alive, so it is the one Mat here that must NOT be owned by it:
        // `Mats.produce` allocates it, releases it if `convertTo` throws, and hands the caller the only
        // reference. Registering it with `own` as well would free the Mat this method returns.
        Mats.produce(AlphaBlendOp)(fgF.convertTo(_, CvType.CV_8U))

  /** Blurs the background behind `mask`, keeping the person sharp. Borrows `image` and `mask`. */
  private[vision] def blur(image: Mat, mask: Mat, strength: Int, feather: Int): Managed[Mat] =
    require(strength >= 1, s"blur strength must be ≥ 1, got $strength")
    requireCompositeInputs(image, mask, feather, BlurBackgroundOp): Unit
    image
      .gaussianBlur(Preconditions.squareKernel(BlurBackgroundOp, strength, "strength"))
      .replacing(bg => alphaBlend(image, bg, mask, feather))

  /** Replaces the background behind `mask` with `background` (resized to fit). Borrows all three. */
  private[vision] def replace(image: Mat, mask: Mat, background: Mat, feather: Int): Managed[Mat] =
    requireCompositeInputs(image, mask, feather, ReplaceBackgroundOp): Unit
    require(!background.empty(), "the background cannot be empty")
    requireRgb8("the background", background)
    background
      .resize(Size(image.cols.toDouble, image.rows.toDouble))
      .replacing(bg => alphaBlend(image, bg, mask, feather))

/** Turns a selfie-segmentation network's output into a person mask.
  *
  * The model is yours (run it through [[Dnn]] — a MODNet, U²-Net, or MediaPipe-selfie ONNX export); this
  * decodes its output tensor into the `CV_8UC1` mask that [[BackgroundEffect]] wants: white over the person,
  * black over the background. The decode is testable on a synthetic tensor, so no download is needed to prove
  * it.
  */
object Segmenter:

  /** Decodes a segmentation output tensor into a binary person mask (`255` = person), scaled to `imageSize`.
    *
    * Accepts contiguous single-channel CV_32F tensors `[1,C,H,W]` or `[C,H,W]`, with positive extents.
    * Batching is unsupported. For any positive C the **last** plane is foreground (including the common C=1
    * foreground-probability and C=2 background/foreground layouts).
    *
    * @param threshold
    *   the probability above which a pixel is the person.
    * @throws CvError.NativeCall
    *   if OpenCV rejects the tensor reshape or resize.
    * @throws IllegalArgumentException
    *   if `imageSize` is not finite and at least one pixel, `output` is not a nonempty contiguous
    *   single-channel CV_32F tensor with positive extents, its rank is not 3 or 4, its batch size is not one,
    *   or `threshold` is outside `[0, 1]`.
    */
  def decodeMask(output: Mat, imageSize: Size, threshold: Float = 0.5f): Image =
    val shape = TensorShape.validate(output, imageSize)
    requireThreshold(threshold)
    val dims = shape.size
    require(dims == 3 || dims == 4, s"expected a [1,C,H,W] or [C,H,W] segmentation tensor, got $dims dims")
    require(dims != 4 || shape.head == 1, s"segmentation batch size must be one, got ${shape.head}")
    // [1, C, H, W] and [C, H, W] share their last three extents.
    val c = shape(dims - 3)
    val h = shape(dims - 2)
    val w = shape(dims - 1)
    val foreground = c - 1 // the last plane is foreground for any C >= 1 (validated above)
    Producing[Image]: keep =>
      Cv.orThrow("Segmenter.decodeMask"):
        Managed.use(output.reshape(1, c)): flat => // c rows x (h*w)
          val plane = Array.ofDim[Float](h * w)
          flat.get(foreground, 0, plane)
          Managed.use(Mat(h, w, CvType.CV_8UC1)): small =>
            val bytes = plane.map(p => (if p >= threshold then 255 else 0).toByte)
            small.put(0, 0, bytes)
            keep(Image.wrap(small.resize(imageSize, Interpolation.Nearest)))

  /** Checks a foreground-probability `threshold` is a finite value in `[0, 1]`. Shared by [[decodeMask]] and
    * `Image.segment`, which checks it before running the network.
    */
  private[vision] def requireThreshold(threshold: Float): Unit =
    require(
      threshold.isFinite && threshold >= 0 && threshold <= 1,
      s"threshold must be in [0,1], got $threshold"
    )

/** The high-level virtual-background verbs on [[Image]] — extension methods so they sit beside the
  * compositing in [[BackgroundEffect]]. `import scalacv.vision.*` gives `image.blurBackground(mask)` and
  * `image.replaceBackground(mask, bg)`.
  */
extension (img: Image)

  /** Runs a selfie-segmentation `Net` over this image and decodes the person mask — the one-call form of blob
    * → forward → [[Segmenter.decodeMask]], ready to hand to [[blurBackground]] or [[replaceBackground]]. The
    * image is only read from (it stays alive, so you can segment then composite in two lines), and the
    * network is borrowed, not released. The returned mask is a new owned `CV_8UC1` [[Image]].
    *
    * The blob knobs mirror [[Dnn.blobFromImage]] and are model-specific; the defaults suit a MediaPipe-selfie
    * or MODNet-style export (RGB input, `[0, 1]` range). When you need the raw output tensor, drop to [[Dnn]]
    * and [[Segmenter.decodeMask]] directly.
    *
    * @param net
    *   a caller-owned segmentation network (see [[Dnn.fromOnnx]]). Stateful — one per thread.
    * @param inputSize
    *   the spatial size the network expects, e.g. `Size(256, 256)`.
    * @param threshold
    *   the foreground probability above which a pixel is the person.
    * @throws CvError.NativeCall
    *   if the network forward pass or mask decode fails in OpenCV.
    * @throws IllegalArgumentException
    *   if `threshold` is outside `[0, 1]` (checked before the network runs), or the network's output is not a
    *   tensor [[Segmenter.decodeMask]] accepts.
    */
  def segment(
      net: Net,
      inputSize: Size,
      threshold: Float = 0.5f,
      scaleFactor: Double = Dnn.RgbUnitScale.scaleFactor,
      mean: Scalar = Dnn.RgbUnitScale.mean,
      swapRB: Boolean = Dnn.RgbUnitScale.swapRB
  ): Image =
    Segmenter.requireThreshold(threshold)
    Producing[Image]: keep =>
      Dnn.infer(net, img.mat, inputSize, Dnn.BlobOptions(scaleFactor, mean, swapRB)): out =>
        keep(Segmenter.decodeMask(out, img.size, threshold))

  /** Video-conferencing blur: keeps the person (where `mask` is white) sharp and blurs the background,
    * feathering the edge. `mask` is a borrowed `CV_8UC1` foreground mask (from [[Segmenter]] or any keying).
    * The image is consumed, also when this throws.
    *
    * @throws IllegalArgumentException
    *   if `mask` is not `CV_8UC1` or differs from the image in size, the image is not `CV_8UC3`, `strength`
    *   is below 1, `feather` is negative, or either is too large for a kernel radius.
    */
  def blurBackground(mask: Image, strength: Int = 15, feather: Int = 7): Image =
    img.transform(source => BackgroundEffect.blur(source, mask.mat, strength, feather))

  /** Replaces the background (where `mask` is black) with `background`, resized to fit and feathered at the
    * edge — a virtual background. `mask` and `background` are borrowed; the image is consumed, also when this
    * throws.
    *
    * @throws IllegalArgumentException
    *   if `mask` is not `CV_8UC1` or differs from the image in size, the image or `background` is not
    *   `CV_8UC3`, or `feather` is negative or too large for a kernel radius.
    */
  def replaceBackground(mask: Image, background: Image, feather: Int = 7): Image =
    img.transform(source => BackgroundEffect.replace(source, mask.mat, background.mat, feather))
