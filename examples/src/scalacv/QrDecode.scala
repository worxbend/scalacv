package scalacv

import org.opencv.core.Mat

import scalacv.vision.*

/** Encodes a payload into a QR code, then decodes it back — a round trip with no fixture file. */
object QrDecode:

  /** Decodes every QR code in the image.
    *
    * @throws IllegalArgumentException
    *   if `image` is empty.
    * @throws CvError.NativeCall
    *   if OpenCV detection fails.
    */
  def run(image: Mat): Seq[String] = Qr.detectAndDecode(image).map(_.text)

  /** Loads the natives, encodes `payload` into a QR code and returns every payload decoded back from it. */
  def roundTrip(payload: String): Seq[String] =
    OpenCv.load()
    Fixtures.qrCode(payload).use(run)

@main def qr(payload: String): Unit =
  QrDecode.roundTrip(payload) match
    case Seq(text) => println(s"decoded: $text")
    case other => println(s"decoded ${other.size} codes: ${other.mkString(", ")}")
