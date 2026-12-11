package scalacv.vision.internal

/** Download mirrors for a model file in the OpenCV Zoo (`github.com/opencv/opencv_zoo`).
  *
  * Both are `media.githubusercontent.com`, **not** `github.com/.../raw` or `raw.githubusercontent.com`: the
  * Zoo keeps its `.onnx` files in Git LFS, and those hosts serve the 131-byte LFS *pointer* for them, which
  * downloads with HTTP 200 and then fails to load as a network. (That pointer does at least carry the file's
  * `oid sha256:`, which is where each model's pinned checksum was cross-checked from.)
  *
  * The first URL pins the commit that last touched the file, so the bytes cannot change under us; the second
  * follows `main` and exists only so a repository reorganisation degrades to a fallback rather than an
  * outage. Both are verified by the checksum regardless, so neither is trusted.
  */
private[vision] object OpenCvZoo:

  private val MediaRoot = "https://media.githubusercontent.com/media/opencv/opencv_zoo/"

  /** The pinned-commit mirror, then the `main` fallback, for `models/<modelDir>/<fileName>`. */
  def mirrors(commit: String, modelDir: String, fileName: String): Seq[String] =
    Seq(commit, "main").map(ref => s"$MediaRoot$ref/models/$modelDir/$fileName")
