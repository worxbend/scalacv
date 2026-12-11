package scalacv

import scalacv.vision.*

/** Screen analysis, headless: locate a template on a synthetic screenshot. Swap the blanks for
  * `Image.read("screenshot.png")` / `Image.read("button.png")` for the real thing.
  */
@main def screenDemo(): Unit =
  OpenCv.load()

  val buttonRect = Rect(120, 40, 24, 24)
  val cropMarginPx = 4
  val cropRect = Rect(
    buttonRect.x - cropMarginPx,
    buttonRect.y - cropMarginPx,
    buttonRect.width + 2 * cropMarginPx,
    buttonRect.height + 2 * cropMarginPx
  )

  Managed.scope: own =>
    val screen = own(
      Image
        .blank(200, 150, Scalar(50, 50, 50))
        .drawRect(buttonRect, Scalar.White, Thickness.Filled)
        .drawRect(buttonRect, Scalar.Black, Thickness.Stroke(2))
    )
    val button = own(screen.copy.crop(cropRect))
    Screen.locate(screen, button) match
      case Some(m) => println(f"found the button at ${m.location} (score ${m.score}%.2f)")
      case None => println("button not found")
    println("OK")
