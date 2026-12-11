package scalacv

import scala.compiletime.testing.{Error as TypeCheckError, typeCheckErrors}

import org.opencv.core.{Mat, MatOfPoint}

/** Pins the parts of the public contract that [[PublicApiTest]]'s JVM-reflection golden cannot see: variance
  * and sealedness. Each sealed check also asserts the error names `sealed`, so it fails if the type is opened
  * up rather than passing on an unrelated compile error.
  */
class ScalaContractTest extends munit.FunSuite:

  private def assertSealedRejection(errors: List[TypeCheckError]): Unit =
    assert(errors.exists(_.message.contains("sealed")), s"expected a sealed-type error, got: $errors")

  test("Releasable is contravariant, so a Mat releaser releases every Mat subtype"):
    summon[Releasable[Mat] <:< Releasable[MatOfPoint]]

  test("an open type compiles as an anonymous subclass, so the sealed checks are not vacuous"):
    assertEquals(typeCheckErrors("new scalacv.Releasable[Int] { def release(a: Int): Unit = () }"), Nil)

  test("CvError is sealed"):
    assertSealedRejection(typeCheckErrors("""new scalacv.CvError("m", null) {}"""))

  test("Thickness is sealed"):
    assertSealedRejection(typeCheckErrors("new scalacv.Thickness { def cvValue: Int = 0 }"))

  test("graphs' Picture is sealed"):
    assertSealedRejection(typeCheckErrors("new scalacv.graphs.Picture {}"))
