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

  test("LoopDetector rejects invalid constructor bounds and 2-channel frames"):
    Rejects.rejects("maxFeatures")(LoopDetector(maxFeatures = 0))
    Rejects.rejects("minMatches")(LoopDetector(minMatches = 0))
    Rejects.rejects("recentExclusion")(LoopDetector(recentExclusion = -1))
    Rejects.rejects("maxKeyframes")(LoopDetector(maxKeyframes = 0))
    scala.util.Using.Manager { use =>
      val detector = use(LoopDetector())
      val twoChannel =
        use(Image.wrap(Managed(org.opencv.core.Mat.zeros(32, 32, org.opencv.core.CvType.CV_8UC2))))
      Rejects.rejects("2-channel")(detector.addKeyframe(twoChannel))
      Rejects.rejects("2-channel")(detector.detect(twoChannel))
      Rejects.rejects("2-channel")(detector.process(twoChannel))
    }.get
