package scalacv

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8

/** The headless demos, run end to end: each must reach its closing `OK` and print the line that proves its
  * scene was actually recognised, not the fallback branch that a broken detector would print instead.
  *
  * Only the self-contained demos are here. `yunet` needs the network, `readmeQuickStart` writes into the
  * working directory, and the rest are GUI or camera driven.
  */
class DemosTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  /** Runs `demo` with its console output captured and returns the printed lines. */
  private def linesOf(demo: => Unit): List[String] =
    val buffer = ByteArrayOutputStream()
    val out = PrintStream(buffer, true, UTF_8)
    try Console.withOut(out)(demo)
    finally out.close()
    buffer.toString(UTF_8).linesIterator.toList

  /** Runs `demo` and asserts it finished, printed `marker` and printed none of `failures`. */
  private def assertDemo(demo: => Unit, marker: String, failures: String*)(using
      munit.Location
  ): List[String] =
    val lines = linesOf(demo)
    val printed = lines.mkString("\n")
    assertEquals(lines.lastOption, Some("OK"), printed)
    assert(lines.exists(_.contains(marker)), s"expected a line containing '$marker' in:\n$printed")
    failures.foreach(failure => assert(!printed.contains(failure), s"printed '$failure':\n$printed"))
    lines

  test("mappingDemo closes the loop back to the first keyframe"):
    assertDemo(mappingDemo(), "loop closed to keyframe 0", "no loop closure")

  test("arDemo finds the one marker it drew"):
    assertDemo(arDemo(), "marker 7 at", "expected one marker")

  test("calibrationDemo recovers the camera and undistorts a frame with it"):
    val lines = assertDemo(calibrationDemo(), "recovered:", "calibration failed", "no board found")
    assert(lines.exists(_.startsWith("undistorted a frame:")), lines.mkString("\n"))

  test("localizationDemo puts the camera back at x = 2"):
    assertDemo(localizationDemo(), "localized at world position (2.00", "could not localize")

  test("screenDemo finds the button it cropped"):
    assertDemo(screenDemo(), "found the button at", "button not found")

  test("motionDemo is still for five frames and reports motion on the jump"):
    val lines = assertDemo(motionDemo(), "frame  5: MOTION")
    (0 until 5).foreach(i => assert(lines.contains(f"frame $i%2d: still"), lines.mkString("\n")))

  test("poseDemo estimates both head poses"):
    val lines = assertDemo(poseDemo(), "frontal", "did not converge")
    assert(lines.exists(_.startsWith("turned")), lines.mkString("\n"))
