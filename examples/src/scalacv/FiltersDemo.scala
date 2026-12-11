package scalacv

import org.opencv.core as cv
import org.opencv.core.CvType
import org.opencv.imgproc.Imgproc

/** The photo-filter library, headless: run the whole Filter catalog over a scene, and false-colour a depth
  * ramp into a heatmap.
  */
@main def filtersDemo(): Unit =
  OpenCv.load()

  def scene(): Image =
    Image
      .blank(120, 90, Scalar(60, 90, 140))
      .drawRect(Rect(15, 15, 36, 36), Scalar(40, 200, 60), Thickness.Filled)
      .drawCircle(Point(85, 45), 22, Scalar(220, 80, 60), Thickness.Filled)

  for f <- Filter.all do
    scene().filter(f).bytes(".png").map(b => println(f"${f.name}%-10s ${b.length} bytes")).getOrThrow

  // Heatmap: a horizontal depth ramp false-coloured with an honest, perceptually-uniform map.
  val rampWidthPx = 200
  val rampHeightPx = 60
  val ramp = Fixtures.drawn(rows = rampHeightPx, cols = rampWidthPx, CvType.CV_8UC1, cv.Scalar(0)): m =>
    for x <- 0 until rampWidthPx do
      Imgproc.line(
        m,
        cv.Point(x, 0),
        cv.Point(x, rampHeightPx - 1),
        cv.Scalar(x * 255.0 / (rampWidthPx - 1)),
        1
      )
  Image
    .wrap(ramp)
    .colorMap(Colormap.Viridis)
    .bytes(".png")
    .map(b => println(s"heatmap    ${b.length} bytes"))
    .getOrThrow
  println("OK")
