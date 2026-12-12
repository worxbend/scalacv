package scalacv.vision

import scalacv.*

/** One recognised word (or line/block, depending on the engine), with where it sits and how sure the engine
  * is. Plain immutable data.
  */
final case class OcrWord(text: String, confidence: Float, box: Rect)

/** The text an [[OcrEngine]] read out of an image. */
final case class OcrResult(text: String, words: Seq[OcrWord] = Seq.empty):

  /** True when nothing legible was found. */
  def isEmpty: Boolean = text.trim.isEmpty

  /** Words at or above `minConfidence`.
    *
    * @throws IllegalArgumentException
    *   if `minConfidence` is NaN.
    */
  def confident(minConfidence: Float = 0.5f): Seq[OcrWord] =
    require(!minConfidence.isNaN, "minConfidence cannot be NaN")
    words.filter(_.confidence >= minConfidence)

/** A pluggable OCR engine.
  *
  * scalacv owns the **OpenCV half** of OCR — the grayscale → denoise → threshold → deskew preprocessing that
  * makes or breaks recognition (`image.forOcr`) — and this contract. The **engine** is yours to supply,
  * because Tesseract (and the cloud OCRs) are heavy, separately-licensed native dependencies that do not
  * belong in a thin OpenCV wrapper. Implementing it is a few lines over `tess4j` or bytedeco's `tesseract`
  * preset — see the OCR guide.
  *
  * {{{
  * val engine: OcrEngine = myTesseractEngine
  * val text = Image.read("scan.jpg").map(img => try Ocr.read(img, engine).text finally img.close())
  * }}}
  *
  * This trait is meant to be implemented by consumers; within a minor release line, any member added to it
  * carries a default implementation, so an existing engine keeps compiling.
  */
trait OcrEngine:

  /** Reads the text in `image`. The image is **borrowed** (read only), not consumed. Implementations get the
    * best results on an image already run through `image.forOcr`.
    */
  def recognize(image: Image): OcrResult

/** High-level OCR: the OpenCV preprocessing, then an engine.
  *
  * The recognition step is delegated to an [[OcrEngine]] you provide; everything up to it — the part that
  * actually decides whether the text comes out clean — is scalacv's.
  */
object Ocr:

  /** Preprocesses `image` for OCR (unless `preprocess` is false) and hands it to `engine`. `image` is
    * borrowed; the prepared copy is made and freed internally.
    */
  def read(image: Image, engine: OcrEngine, preprocess: Boolean = true): OcrResult =
    if preprocess then
      // A colour input goes straight to grey: cloning it first would copy every channel only to drop them.
      val start = if image.channels >= 3 then Image.wrap(Mats.grayscale(image.mat)) else image.copy
      val prepared = start.forOcr()
      Cleanup.releasingAfter(prepared.close())(engine.recognize(prepared))
    else engine.recognize(image)

/** The high-level OCR-preparation verb on [[Image]] — an extension method so the preprocessing pipeline lives
  * beside [[Ocr]]. `import scalacv.vision.*` gives `image.forOcr()`.
  */
extension (img: Image)

  /** Prepares this image for OCR — the OpenCV half of the pipeline: grayscale → denoise → adaptive threshold
    * → deskew, producing a clean, upright, binarised image an [[OcrEngine]] can read well. Feed the result to
    * [[Ocr.read]] with `preprocess = false`, or just call `Ocr.read(image, engine)` which does this for you.
    *
    * @param denoise
    *   median-blur radius applied before thresholding; `0` skips it.
    * @param blockSize
    *   the adaptive-threshold neighbourhood (odd, ≥ 3).
    * @param c
    *   the adaptive-threshold bias — raise it to keep less ink.
    * @throws IllegalArgumentException
    *   if `denoise` is too large for a kernel side or `blockSize` is not odd and ≥ 3. Both are checked before
    *   any step runs, so a rejected call leaves this image unspent.
    */
  def forOcr(denoise: Int = 1, blockSize: Int = 15, c: Double = 10): Image =
    if denoise > 0 then Preconditions.requireKernelRadius("medianBlur", denoise)
    Preconditions.requireAdaptiveBlockSize(blockSize)
    require(c.isFinite, s"adaptiveThreshold c must be finite, got $c")
    val gray = if img.channels >= 3 then img.gray else img
    val cleaned = if denoise > 0 then gray.medianBlur(denoise) else gray
    cleaned.adaptiveThreshold(blockSize = blockSize, c = c).deskew()
