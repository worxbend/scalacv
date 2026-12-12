package scalacv.vision

import scala.annotation.tailrec

import org.opencv.core.{Core, CvType, Mat, Scalar as CvScalar}
import org.opencv.imgproc.Imgproc

import scalacv.*

/** One template-match hit — where a template was found and how well it matched. */
final case class TemplateMatch(location: Rect, score: Double)

/** Screen (and screenshot) analysis: finding a known sub-image, and spotting what changed between two
  * captures.
  *
  * The staple of screen automation and visual testing — "is this button on screen, and where?", "what changed
  * since the last frame?". It is ordinary template matching and differencing, no model involved.
  *
  * {{{
  * import scalacv.*
  * import scalacv.vision.*
  * OpenCv.load()
  *
  * // Each image is closed when its block ends; a read failure is a Left.
  * val found = Image.reading("screenshot.png"): screen =>
  *   Image.reading("button.png")(template => Screen.locate(screen, template))
  * found.flatten // Either[CvError, Option[TemplateMatch]]
  * }}}
  */
object Screen:

  /** The default normalised-correlation floor for [[locate]] and [[findAll]]: a confident match. */
  private[vision] inline val DefaultMinScore = 0.8

  /** Finds the single best occurrence of `template` in `image`, or `None` if nothing matches at or above
    * `minScore`. Both images are borrowed. `minScore` is a normalised correlation in `[-1, 1]`; `0.8`+ is a
    * confident match.
    *
    * @throws IllegalArgumentException
    *   if `image` or `template` is empty, `template` is larger than `image`, or `minScore` is outside
    *   `[-1, 1]`.
    * @throws CvError.NativeCall
    *   if OpenCV's `matchTemplate` rejects the pair (for example, mismatched types), or a later native step
    *   of the search fails.
    */
  def locate(image: Image, template: Image, minScore: Double = DefaultMinScore): Option[TemplateMatch] =
    findAll(image, template, minScore, maxMatches = 1).headOption

  /** Finds up to `maxMatches` non-overlapping occurrences of `template`, best first, each at or above
    * `minScore`. After each hit all overlapping top-left positions are excluded.
    *
    * @throws IllegalArgumentException
    *   if `image` or `template` is empty, `template` is larger than `image`, `maxMatches` is below 1, or
    *   `minScore` is outside `[-1, 1]`.
    * @throws CvError.NativeCall
    *   if OpenCV's `matchTemplate` rejects the pair (for example, mismatched types), or a later native step
    *   of the search fails.
    */
  def findAll(
      image: Image,
      template: Image,
      minScore: Double = DefaultMinScore,
      maxMatches: Int = 20
  ): Seq[TemplateMatch] =
    val img = image.mat
    val tmpl = template.mat
    Preconditions.requireNonEmpty("Screen.findAll", img)
    Preconditions.requireNonEmpty("Screen.findAll (template)", tmpl)
    require(
      tmpl.rows <= img.rows && tmpl.cols <= img.cols,
      s"the template (${tmpl.cols}x${tmpl.rows}) is larger than the image (${img.cols}x${img.rows})"
    )
    require(maxMatches >= 1, s"maxMatches must be at least 1, got $maxMatches")
    val (tw, th) = (tmpl.cols, tmpl.rows)
    require(minScore >= -1 && minScore <= 1, s"minScore must be in [-1, 1], got $minScore")
    Managed.scope: own =>
      val result = own(Mat())
      Cv.orThrow("matchTemplate")(Imgproc.matchTemplate(img, tmpl, result, Imgproc.TM_CCOEFF_NORMED))
      Cv.orThrow("Screen.findAll"):
        val eligible = own(Mat(result.rows, result.cols, CvType.CV_8UC1, CvScalar(255)))
        @tailrec
        def search(acc: List[TemplateMatch], found: Int): List[TemplateMatch] =
          if found >= maxMatches then acc.reverse
          else
            val mm = Core.minMaxLoc(result, eligible)
            // An all-zero mask makes minMaxLoc report location (-1, -1): the search is exhausted. Checked
            // before the score, since with minScore == -1 the sentinel value would otherwise pass as a hit.
            if mm.maxLoc.x < 0 || !(mm.maxVal.isFinite && mm.maxVal >= minScore) then acc.reverse
            else
              val hit = Rect(mm.maxLoc.x.toInt, mm.maxLoc.y.toInt, tw, th)
              excludeOverlapping(eligible, hit)
              search(TemplateMatch(hit, mm.maxVal) :: acc, found + 1)
        search(Nil, 0)

  /** Clears, in the `eligible` mask (one cell per top-left position), every position whose template-sized
    * rectangle overlaps `hit`. The mask, not a correlation-domain sentinel, represents exhaustion (including
    * minScore == -1).
    */
  private def excludeOverlapping(eligible: Mat, hit: Rect): Unit =
    val x0 = math.max(0, hit.x - hit.width + 1)
    val y0 = math.max(0, hit.y - hit.height + 1)
    val x1 = math.min(eligible.cols.toLong, hit.x.toLong + hit.width).toInt
    val y1 = math.min(eligible.rows.toLong, hit.y.toLong + hit.height).toInt
    Managed.use(eligible.submat(y0, y1, x0, x1))(Mats.fill(_, CvScalar(0)))

  /** The regions that changed between two same-size captures — a one-shot screen diff. Both are borrowed; the
    * result is plain `Rect` data (largest first).
    *
    * @param threshold
    *   per-pixel intensity delta that counts as changed.
    * @param minArea
    *   changed blobs whose bounding box covers fewer than this many pixels are ignored.
    * @throws IllegalArgumentException
    *   if `threshold` is outside `[0, 255]`, `minArea` is negative, either capture is empty, the two captures
    *   differ in size, channel count or depth, they are not 8-bit, or they have 2 channels (neither grey nor
    *   convertible to grey).
    * @throws CvError.NativeCall
    *   if a native differencing, thresholding or contour step fails.
    */
  def diff(before: Image, after: Image, threshold: Int = 25, minArea: Int = 100): Seq[Rect] =
    ChangeMask.requireThreshold(threshold)
    ChangeMask.requireMinArea(minArea)
    val a = before.mat
    val b = after.mat
    Preconditions.requireNonEmpty("Screen.diff (before)", a)
    Preconditions.requireNonEmpty("Screen.diff (after)", b)
    require(
      a.rows == b.rows && a.cols == b.cols,
      s"the two captures must be the same size, got ${a.cols}x${a.rows} and ${b.cols}x${b.rows}"
    )
    // Size alone is not enough: `absdiff` also requires matching channel count and depth, and a mismatch
    // there escapes as a raw CvException from native code. Reject it up front, as a programmer error.
    require(
      a.channels() == b.channels() && a.depth() == b.depth(),
      s"the two captures must have the same type, got ${CvType.typeToString(a.`type`())} and " +
        s"${CvType.typeToString(b.`type`())}"
    )
    ChangeMask.requireEightBit(a, "the captures")
    a.absdiff(b)
      .use: d =>
        Mats
          .grayscale(d)
          .use(gray => ChangeMask.use(gray, threshold)(merged => Mats.blobs(merged, minArea)))
