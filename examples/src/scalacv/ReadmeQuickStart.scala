package scalacv

import org.opencv.objdetect.FaceDetectorYN

import scalacv.vision.*

/** Runs README.md's `scopedEdges` and `lowLevelEdges` quick-start snippets against the image at `path`.
  * `threadedEdges` is run by ExamplesTest; `annotated` is compile-checked only.
  *
  * A README that does not compile is a bug report waiting to happen. The docs microsite type-checks its own
  * snippets through mdoc; [[ReadmeSnippets]] keeps the front page honest the same way.
  */
@main def readmeQuickStart(path: String): Unit =
  OpenCv.load()

  ReadmeSnippets.scopedEdges(path) match
    case Right(()) => println("wrote edges.png")
    case Left(error) => println(s"failed: ${error.getMessage}")

  ReadmeSnippets.lowLevelEdges(path) match
    case Right(bytes) => println(s"encoded ${bytes.length} bytes of edges")
    case Left(error) => println(s"failed: ${error.getMessage}")

/** Every snippet in README.md's quick start, in README order. Keep the two in sync: each body is the README
  * snippet, except that the file name is the `path` parameter and the result type is written out.
  */
private[scalacv] object ReadmeSnippets:

  /** High-level: `reading` scopes the image, and every intermediate frees itself. */
  def scopedEdges(path: String): Either[CvError, Unit] =
    Image.reading(path)(img => img.gray.blur(2).canny(80, 160).write("edges.png")).flatten

  /** The `read`/`flatMap` form, threading the `Either` yourself. */
  def threadedEdges(path: String): Either[CvError, Unit] =
    Image.read(path).flatMap(_.gray.blur(2).canny(80, 160).write("edges.png"))

  /** Detect, annotate and drop to plain data, through the optional vision layer. */
  def annotated(path: String, detector: FaceDetectorYN): Either[CvError, Unit] =
    Image
      .reading(path) { img =>
        val codes = img.qrCodes
        img
          .markFaces(img.faces(detector))
          .drawText(s"${codes.size} codes", Point(10, 30))
          .write("annotated.png")
      }
      .flatten

  /** Low-level: `mat` borrows the handle for the mid-level extension ops and the full `org.opencv.*` surface.
    */
  def lowLevelEdges(path: String): Either[CvError, Array[Byte]] =
    Image
      .reading(path) { img =>
        img.mat
          .cvtColor(ColorConversion.BgrToGray)
          .pipe(_.gaussianBlur(Size(5, 5)))
          .pipe(_.canny(80, 160))
          .use(Images.encode(_, ".png"))
      }
      .flatten
