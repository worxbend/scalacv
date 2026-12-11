package scalacv.zio

import java.nio.file.{Files, Path}

import _root_.zio.*

import scalacv.*

/** Scope-owned files the zio specs share, so every spec creates and deletes fixtures one way. */
object ZioFixtures:

  /** A temp file owned by the current scope: deleted when the scope closes, pass or fail. */
  def tempFile(prefix: String, suffix: String): ZIO[Scope, Throwable, Path] =
    ZIO.acquireRelease(ZIO.attemptBlocking(Files.createTempFile(prefix, suffix)))(path =>
      nativeFinalizer(Files.deleteIfExists(path): Unit)
    )

  /** A scope-owned 8x8 white PNG. */
  def blankPng(prefix: String): ZIO[Scope, Throwable, Path] =
    tempFile(prefix, ".png").flatMap: path =>
      ZIO.attemptBlocking(Image.blank(8, 8, Scalar.White).write(path.toString)).flatMap(fromCv(_)).as(path)
