package scalacv

import org.bytedeco.javacpp.Loader

/** Platform facts and file-format constants that several test modules assert against. */
object TestPlatform:

  /** Whether this platform's classifier jar ships the Haar cascades: windows-x86_64 ships an empty `share/`,
    * so no cascade can be resolved there.
    */
  val cascadesShipped: Boolean = !Loader.getPlatform.startsWith("windows")

  /** The first four bytes of the PNG file signature: enough to tell a PNG from any other encoding. */
  val PngSignature: Seq[Byte] = Seq(0x89.toByte, 'P'.toByte, 'N'.toByte, 'G'.toByte)
