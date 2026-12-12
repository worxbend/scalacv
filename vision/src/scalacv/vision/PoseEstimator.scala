package scalacv.vision

import org.opencv.core.Mat
import org.opencv.dnn.Net

import scalacv.*

/* The pose-estimation decode: how a keypoint network's output tensor becomes a [[Pose]], and the one-call
 * `image.estimatePose(net, ...)` that runs blob → forward → decode. The data model it decodes into lives in
 * Pose.scala.
 */

/** How a pose network encodes its keypoints in the tensor `forward` returns — see [[PoseEstimator]]. */
enum KeypointLayout:

  /** Direct regression, `[1, 1, K, 3]` rows of `(y, x, score)` normalised to `[0, 1]` — MoveNet's format. */
  case Regression

  /** One heatmap per keypoint, `[1, K, H, W]`; each keypoint is the arg-max of its plane — OpenPose's format.
    */
  case Heatmap

/** Human-pose (skeleton) estimation over a keypoint network run through [[Dnn]].
  *
  * MediaPipe's models ship as TFLite; OpenCV's inference path — and therefore scalacv's — is ONNX, so this is
  * built the way [[FaceDetect]] and [[Dnn]] are: **you bring the model** (`Dnn.fromOnnx`), and scalacv
  * provides the typed result and the decode. The two common output layouts are both handled
  * ([[PoseEstimator.decode]]), so a MoveNet or an OpenPose export drops in by naming its [[KeypointLayout]]
  * and [[PoseTopology]].
  *
  * {{{
  * // With a caller-loaded Net (see Dnn): blob, forward and decode in one call.
  * val pose = image.estimatePose(net, Size(192, 192), KeypointLayout.Regression)
  *
  * // The same steps by hand, when you need the blob or the raw output tensor:
  * val blob =
  *   Dnn.blobFromImage(image.mat, scaleFactor = 1.0 / 255, size = Some(Size(192, 192)), swapRB = true)
  * val manual = blob.use { b =>
  *   Dnn.forward(net, b).use(out => PoseEstimator.decode(out, image.size, KeypointLayout.Regression))
  * }
  * }}}
  *
  * For hand and head pose see [[PoseTopology.Hand21]] and [[HeadPose]].
  */
object PoseEstimator:

  /** Decodes a network's output tensor into a [[Pose]] in image pixels.
    *
    * Tensors must be contiguous single-channel CV_32F with positive extents and batch size one. Regression
    * also accepts 2-D `[K,3]` rows.
    *
    * @param output
    *   the Mat from `Dnn.forward`.
    * @param imageSize
    *   the size of the image the keypoints should be scaled to.
    * @param layout
    *   how the tensor encodes keypoints — see [[KeypointLayout]].
    * @param topology
    *   the naming/connectivity; its `size` must match the model's keypoint count.
    * @throws IllegalArgumentException
    *   if `imageSize` is not finite and at least one pixel, if `output` is not a nonempty contiguous
    *   single-channel CV_32F tensor with positive extents, or if its shape or batch size is not one the
    *   `layout` accepts.
    * @throws CvError.NativeCall
    *   if the tensor's value count, rank or keypoint count does not match the `layout` and `topology`.
    */
  def decode(
      output: Mat,
      imageSize: Size,
      layout: KeypointLayout,
      topology: PoseTopology = PoseTopology.CocoBody17
  ): Pose =
    layout match
      case KeypointLayout.Regression => decodeRegression(output, imageSize, topology)
      case KeypointLayout.Heatmap => decodeHeatmap(output, imageSize, topology)

  /** `[1, 1, K, 3]` rows of `(y, x, score)`, normalised — MoveNet. */
  private def decodeRegression(output: Mat, imageSize: Size, topology: PoseTopology): Pose =
    val k = topology.size
    val shape = TensorShape.validate(output, imageSize)
    // Validate before reshape: a model whose output is not K×(y,x,score) makes `reshape` throw a raw
    // CvException about total-size mismatch. Name it instead, the way FaceDetect names a wrong column count.
    val expected = k.toLong * 3
    if output.total() != expected then
      throw layoutMismatch(
        KeypointLayout.Regression,
        s"expected $expected values (K=$k keypoints × (y, x, score)) " +
          s"but the model produced ${output.total()}."
      )
    require(
      shape == Vector(k, 3) || shape == Vector(1, 1, k, 3),
      s"regression requires [K,3] or [1,1,K,3], got ${shape.mkString("[", ",", "]")}"
    )
    Cv.orThrow("PoseEstimator.decode"):
      Managed.use(output.reshape(1, k)): flat => // k rows x 3 cols (y, x, score)
        val names = topology.names.toIndexedSeq
        val row = Array.ofDim[Float](3)
        val kps = (0 until k).map: i =>
          flat.get(i, 0, row)
          Keypoint(names(i), Point(row(1) * imageSize.width, row(0) * imageSize.height), row(2))
        Pose(kps, topology)

  /** `[1, K, H, W]` — one heatmap per keypoint; each keypoint is the arg-max of its plane. OpenPose. */
  private def decodeHeatmap(output: Mat, imageSize: Size, topology: PoseTopology): Pose =
    // Validated first, as in decodeRegression: an empty or non-CV_32F tensor is a caller error, whatever its
    // rank.
    val shape = TensorShape.validate(output, imageSize)
    // `size(1..3)` reads dimensions that only exist on a 4-D [1, K, H, W] tensor; on anything else it
    // throws a raw CvException. Name the shape mismatch up front, mirroring FaceDetect's wrong-column-count
    // error.
    if shape.size != 4 then
      throw layoutMismatch(
        KeypointLayout.Heatmap,
        s"expected a 4-D [1, K, H, W] heatmap tensor but the model produced a ${shape.size}-D output."
      )
    require(shape.head == 1, s"heatmap batch size must be one, got ${shape.head}")
    val k = shape(1)
    val h = shape(2)
    val w = shape(3)
    // A plane count that disagrees with the topology is a malformed model output, the same failure class as
    // the dims check above — so it is the same NativeCall, not a programmer-error IllegalArgumentException.
    if k != topology.size then
      throw layoutMismatch(
        KeypointLayout.Heatmap,
        s"the model has $k keypoints but ${topology.names.size} were named."
      )
    Cv.orThrow("PoseEstimator.decode"):
      Managed.use(output.reshape(1, k)): flat => // k rows x (h*w) cols
        val names = topology.names.toIndexedSeq
        val plane = Array.ofDim[Float](h * w)
        val kps = (0 until k).map: c =>
          flat.get(c, 0, plane)
          val (best, score) = argMax(plane)
          val py = best / w
          val px = best % w
          Keypoint(
            names(c),
            Point(px.toDouble / w * imageSize.width, py.toDouble / h * imageSize.height),
            score
          )
        Pose(kps, topology)

  /** The index of the highest score in `plane` and that score, NaN-safe. */
  private def argMax(plane: Array[Float]): (Int, Float) =
    // Seeded below every real score so a NaN in cell 0 cannot win: NaN compares false both ways, so a
    // NaN seed would never be beaten.
    var best = 0
    var bestVal = Float.NegativeInfinity
    var idx = 0
    while idx < plane.length do
      if plane(idx) > bestVal then
        bestVal = plane(idx)
        best = idx
      idx += 1
    // Nothing beat the seed (an all-NaN or all -Infinity plane): report cell 0's own score, as before.
    val score = if bestVal == Float.NegativeInfinity then plane(best) else bestVal
    (best, score)

  /** The malformed-output error for a tensor that is not the `layout` model a topology decodes. */
  private def layoutMismatch(layout: KeypointLayout, detail: String): CvError =
    val name = layout match
      case KeypointLayout.Regression => "regression"
      case KeypointLayout.Heatmap => "heatmap"
    internal.ModelOutput.mismatch(
      s"decoding the pose $name output",
      s"$detail This is not the $name pose model this topology decodes."
    )

/** The one-call pose pipeline on [[Image]] — an extension method so it lives beside the estimator rather than
  * in the image class. `import scalacv.vision.*` gives `image.estimatePose(net, ...)`.
  */
extension (img: Image)

  /** Runs a keypoint `Net` over this image and decodes a [[Pose]] — the one-call form of the blob → forward →
    * decode dance, the pose counterpart to `image.faces(detector)`. The image is only read from (it stays
    * alive), and the network is borrowed, not released.
    *
    * The blob knobs mirror [[Dnn.blobFromImage]] and are model-specific — the defaults suit a MoveNet-style
    * export (RGB input, `[0, 1]` range); pass the values your model documents. For a network whose output
    * layout or keypoint scheme differs, name the [[KeypointLayout]] and [[PoseTopology]]. When you need the
    * intermediate blob or output tensor, drop to [[Dnn]] and [[PoseEstimator.decode]] directly.
    *
    * @param net
    *   a caller-owned pose network (see [[Dnn.fromOnnx]]). Stateful — do not share one across threads.
    * @param inputSize
    *   the spatial size the network expects, e.g. `Size(192, 192)` for MoveNet Lightning.
    * @param layout
    *   how the output tensor encodes keypoints — see [[KeypointLayout]].
    * @param topology
    *   the keypoint naming and connectivity; its `size` must match the model's keypoint count.
    * @param scaleFactor
    *   the multiplier applied to every pixel value after `mean` is subtracted.
    * @param mean
    *   subtracted per channel before scaling, in the blob's channel order (see [[Dnn.blobFromImage]]).
    * @param swapRB
    *   whether to swap the first and third channels — `true` feeds this BGR image to an RGB-trained model.
    * @throws IllegalArgumentException
    *   if this image is empty, `inputSize` truncates to a zero extent, `net` has no layers, or the output
    *   tensor is malformed in a way [[PoseEstimator.decode]] treats as a caller error.
    * @throws CvError.NativeCall
    *   if inference fails, or the output does not match `layout` and `topology` (see
    *   [[PoseEstimator.decode]]).
    */
  def estimatePose(
      net: Net,
      inputSize: Size,
      layout: KeypointLayout,
      topology: PoseTopology = PoseTopology.CocoBody17,
      scaleFactor: Double = Dnn.RgbUnitScale.scaleFactor,
      mean: Scalar = Dnn.RgbUnitScale.mean,
      swapRB: Boolean = Dnn.RgbUnitScale.swapRB
  ): Pose =
    Dnn.infer(net, img.mat, inputSize, Dnn.BlobOptions(scaleFactor, mean, swapRB)): out =>
      PoseEstimator.decode(out, img.size, layout, topology)
