package scalacv

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8

import scala.util.control.NonFatal

/** The headless demos, run end to end: each must reach its closing `OK` and print the line that proves its
  * scene was actually recognised, not the fallback branch that a broken detector would print instead.
  *
  * Every self-contained headless demo is here. The exclusions: `yunet` downloads its model over the network,
  * `readmeQuickStart` writes into the working directory (ExamplesTest drives its snippets in the sandbox),
  * `smoke` and `jvmReport` are CI diagnostics, and the examples-gui module needs a display.
  */
class DemosTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  /** Runs `demo` with its console output captured and returns the printed lines. A demo that throws fails the
    * test with everything it printed before throwing.
    */
  private def linesOf(demo: => Unit)(using munit.Location): List[String] =
    val buffer = ByteArrayOutputStream()
    val out = PrintStream(buffer, true, UTF_8)
    try Console.withOut(out)(demo)
    catch case NonFatal(e) => fail(s"demo threw; it printed:\n${buffer.toString(UTF_8)}", e)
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

  /** The first match of `pattern` in `lines`, as its capture groups. */
  private def captured(lines: List[String], pattern: scala.util.matching.Regex)(using
      munit.Location
  ): List[String] =
    lines.iterator
      .flatMap(pattern.findFirstMatchIn)
      .nextOption()
      .map(_.subgroups)
      .getOrElse(fail(s"no line matches $pattern in:\n${lines.mkString("\n")}"))

  test("mappingDemo closes the loop back to the first keyframe and reads the occupancy grid"):
    val lines = assertDemo(mappingDemo(), "loop closed to keyframe 0", "no loop closure")
    assert(lines.contains("occupancy: obstacle ahead=true, path at 1m free=true"), lines.mkString("\n"))

  test("arDemo finds the one marker it drew"):
    assertDemo(arDemo(), "marker 7 at", "expected one marker")

  test("calibrationDemo recovers the camera and undistorts a frame with it"):
    val lines = assertDemo(calibrationDemo(), "recovered:", "calibration failed", "no board found")
    val recovered = """recovered:\s+fx=(\S+)\s+fy=(\S+)\s+centre=\((\S+), (\S+)\)""".r
    val Seq(fx, fy, cx, cy) = captured(lines, recovered).map(_.toDouble): @unchecked
    assertEqualsDouble(fx, 800.0, 16.0)
    assertEqualsDouble(fy, 800.0, 16.0)
    assertEqualsDouble(cx, 320.0, 6.4)
    assertEqualsDouble(cy, 240.0, 4.8)
    val Seq(rms) = captured(lines, """RMS reprojection error: (\S+) px""".r).map(_.toDouble): @unchecked
    assert(rms < 1.0, s"RMS reprojection error $rms px is too high")
    assert(lines.exists(_.startsWith("undistorted a frame:")), lines.mkString("\n"))

  test("localizationDemo puts the camera back at x = 2 and steers around the obstacle"):
    val lines = assertDemo(localizationDemo(), "localized at world position (2.00", "could not localize")
    assert(lines.contains("steering: Left (clearance ahead 0.14)"), lines.mkString("\n"))

  test("screenDemo finds the button it cropped"):
    assertDemo(screenDemo(), "found the button at", "button not found")

  test("motionDemo reports motion only on the jump frame"):
    val lines = assertDemo(motionDemo(), "frame  5: MOTION")
    (0 until 10)
      .filterNot(_ == 5)
      .foreach(i => assert(lines.contains(f"frame $i%2d: still"), lines.mkString("\n")))
    assertEquals(lines.count(_.contains("MOTION")), 1, lines.mkString("\n"))

  test("poseDemo estimates both head poses, and the turned head yaws away from the frontal one"):
    val lines = assertDemo(poseDemo(), "frontal", "did not converge")
    val Seq(frontalYaw) = captured(lines, """^frontal\s+yaw=\s*(\S+)""".r).map(_.toDouble): @unchecked
    val Seq(turnedYaw) = captured(lines, """^turned\s+yaw=\s*(\S+)""".r).map(_.toDouble): @unchecked
    assert(math.abs(turnedYaw - frontalYaw) > 5.0, s"frontal yaw $frontalYaw vs turned yaw $turnedYaw")

  test("gestureDemo recognises every synthetic hand"):
    val lines = assertDemo(gestureDemo(), "fist", "Unknown")
    Seq(
      "fist" -> "Fist",
      "point" -> "Pointing",
      "victory" -> "Victory",
      "thumbs up" -> "ThumbsUp",
      "open palm" -> "OpenPalm"
    ).foreach: (label, gesture) =>
      assert(lines.contains(f"$label%-10s -> $gesture"), lines.mkString("\n"))

  test("trackingDemo keeps the two objects on two tracks"):
    assertDemo(trackingDemo(), "distinct objects seen: 2")

  test("faceRecognitionDemo recognises the enrolled face and rejects the stranger"):
    val lines = assertDemo(faceRecognitionDemo(), "recognised ada", "no match above the threshold")
    assert(lines.contains("stranger identified as: None"), lines.mkString("\n"))

  test("graphicsDemo renders all twenty animation frames"):
    assertDemo(graphicsDemo(), "animation:      20 frames")

  test("navigationDemo spots the obstacle"):
    assertDemo(navigationDemo(), "obstacle at")

  test("interopDemo round-trips through a BufferedImage"):
    assertDemo(interopDemo(), "back to Image: 120x120")

  test("filtersDemo runs the whole Filter catalog and the heatmap"):
    val lines = assertDemo(filtersDemo(), "heatmap")
    Filter.all.foreach(f => assert(lines.exists(_.startsWith(f"${f.name}%-10s ")), lines.mkString("\n")))

  test("conferenceDemo blurs and replaces the background"):
    val lines = assertDemo(conferenceDemo(), "blurred background:")
    assert(lines.exists(_.startsWith("virtual background:")), lines.mkString("\n"))

  test("ocrDemo prepares the page for recognition"):
    assertDemo(ocrDemo(), "prepared page:")

  test("imagePipeline finds the marker it drew and encodes both images"):
    val lines = assertDemo(imagePipeline(), "aruco markers found: 1")
    assert(lines.exists(_.startsWith("edges:")), lines.mkString("\n"))
    assert(lines.exists(_.startsWith("annotated:")), lines.mkString("\n"))

  test("cameraDemo runs its whole recorded pipeline"):
    val lines = linesOf(cameraDemo())
    val printed = lines.mkString("\n")
    assert(lines.lastOption.exists(_.startsWith("OK: wrote 15 edge frames")), printed)
    assert(!lines.exists(_.contains("pipeline failed")), printed)
