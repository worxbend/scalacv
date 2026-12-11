package scalacv

import scalacv.vision.*

/** The SLAM mapping helpers: loop-closure detection. The occupancy grid lives in `OccupancyGridTest`. */
class MappingTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  private def place(seed: Int): Image = SyntheticScenes.place(seed, blocks = 7)

  test("loop detector recognises a revisited place and ignores a novel one"):
    val detector = LoopDetector(minMatches = 25, recentExclusion = 2)
    try
      for s <- 1 to 6 do
        val img = place(s)
        try detector.process(img)
        finally img.close()
      assertEquals(detector.keyframeCount, 6)

      // Revisit place 1 (keyframe 0, old enough not to be excluded).
      val revisit = place(1)
      try
        detector.detect(revisit) match
          case Some(loop) => assertEquals(loop.keyframe, 0, s"should close the loop to place 1, got $loop")
          case None => fail("a revisit of place 1 should be detected")
      finally revisit.close()

      // A place never seen before is not a loop.
      val novel = place(999)
      try assert(detector.detect(novel).isEmpty, "a novel place must not register a loop")
      finally novel.close()
    finally detector.close()
