package scalacv

import java.util.concurrent.{CountDownLatch, TimeUnit}

import scala.util.Using

import org.opencv.core as cv
import org.opencv.core.{CvType, Mat}
import org.opencv.imgproc.Imgproc
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll

import scalacv.Rejects.rejects
import scalacv.TestEither.orFail
import scalacv.vision.*

/** Object tracking: IoU, the Kalman smoother, single-object CSRT tracking, and SORT-lite identity. */
class TrackingTest extends munit.ScalaCheckSuite:

  override def beforeAll(): Unit = OpenCv.load()

  /** A frame with a white square whose centre is at `cx`, on black. */
  private def frame(cx: Int): Image =
    val m = Mat(200, 200, CvType.CV_8UC3, cv.Scalar(0, 0, 0))
    Cleanup.releasingOnFailure(m.release()):
      Imgproc.rectangle(m, cv.Point(cx - 15, 85), cv.Point(cx + 15, 115), cv.Scalar(255, 255, 255), -1)
      Image.wrap(Managed(m))

  test("IoU is 1 for identical boxes, 0 for disjoint, and partial for overlap"):
    assertEquals(ObjectTracker.iou(Rect(0, 0, 10, 10), Rect(0, 0, 10, 10)), 1.0)
    assertEquals(ObjectTracker.iou(Rect(0, 0, 10, 10), Rect(50, 50, 10, 10)), 0.0)
    val half = ObjectTracker.iou(Rect(0, 0, 10, 10), Rect(5, 0, 10, 10))
    assert(half > 0.3 && half < 0.4, s"half-overlap IoU should be ~1/3, got $half")

  test("a Kalman filter learns velocity and extrapolates past the last measurement"):
    val k = Kalman.point(Point(0, 0))
    try
      var last = Point(0, 0)
      for i <- 1 to 6 do
        k.predict()
        last = k.correct(Point(i * 10.0, 0))
      val predicted = k.predict()
      assert(predicted.x > last.x, s"should extrapolate forward past ${last.x}, got ${predicted.x}")
      assert(predicted.x > 40, s"velocity should have built up, got ${predicted.x}")
      assert(math.abs(predicted.y) < 5, s"y should stay near 0, got ${predicted.y}")
    finally k.close()

  test("Kalman survives its setup releasing the filter's own internal matrices (refcount assumption)"):
    // Kalman.point wraps kf.get_transitionMatrix()/get_measurementMatrix()/... in Managed.use and
    // release()s them. That is safe ONLY because the OpenCV Java binding returns a refcount-sharing
    // header copy, so release drops the extra refcount and the filter's member survives. This pins
    // that assumption: had a release actually freed the transition matrix, a long run would diverge.
    val k = Kalman.point(Point(0, 0))
    try
      for i <- 1 to 500 do
        k.predict()
        k.correct(Point(i.toDouble, i * 0.5)) // a steady diagonal track
      val p = k.predict() // one step past the last measurement (i = 500)
      assert(math.abs(p.x - 501.0) < 15, s"x should still track the line after 500 steps, got ${p.x}")
      assert(math.abs(p.y - 250.5) < 15, s"y should still track the line after 500 steps, got ${p.y}")
    finally k.close()

  test("Kalman.correct rejects a non-finite measurement before it can poison the filter"):
    val k = Kalman.point(Point(0, 0))
    try
      rejects("measurement must be finite")(k.correct(Point(Double.NaN, 0)))
      rejects("measurement must be finite")(k.correct(Point(0, Double.PositiveInfinity)))
      val p = k.correct(Point(0, 0))
      assert(p.x.isFinite && p.y.isFinite, s"the filter should be untouched by the rejected input, got $p")
    finally k.close()

  test("Kalman.point rejects a non-finite initial point and non-finite or non-positive noise"):
    rejects("initial must be finite")(Kalman.point(Point(Double.NaN, 0)))
    rejects("processNoise must be finite and positive")(Kalman.point(Point(0, 0), processNoise = Double.NaN))
    rejects("measurementNoise must be finite and positive"):
      Kalman.point(Point(0, 0), measurementNoise = Double.NaN)
    rejects("processNoise must be finite and positive")(Kalman.point(Point(0, 0), processNoise = 0))
    rejects("measurementNoise must be finite and positive")(Kalman.point(Point(0, 0), measurementNoise = -1))

  test("a CSRT tracker follows an object across frames"):
    Using
      .Manager: use =>
        val tracker = use(Tracker.create(TrackerKind.Csrt).orFail)
        val f0 = use(frame(50))
        tracker.init(f0, Rect(35, 85, 30, 30))
        val f1 = use(frame(90))
        val box = tracker.update(f1).orFail("the tracker should still have the object")
        val centreX = box.x + box.width / 2
        assert(centreX > 65, s"the box should have followed the square rightward, centre x=$centreX")
      .get

  test("a second init re-seeds a CSRT tracker on the new box"):
    // CSRT only: KCF on this OpenCV build throws a native size mismatch from the update after a re-init.
    Using
      .Manager: use =>
        val tracker = use(Tracker.create(TrackerKind.Csrt).orFail)
        val first = use(frame(50))
        tracker.init(first, Rect(35, 85, 30, 30))
        tracker.update(first): Unit
        val moved = use(frame(150))
        val reseeded = Rect(135, 85, 30, 30)
        tracker.init(moved, reseeded)
        val box = tracker.update(moved).orFail("CSRT should track the re-seeded object")
        assert(ObjectTracker.iou(box, reseeded) > 0.5, s"CSRT stayed on the old seed: $box")
      .get

  test("a CSRT tracker reports None once the object is gone from the frame"):
    Using
      .Manager: use =>
        val tracker = use(Tracker.create(TrackerKind.Csrt).orFail)
        val seeded = use(frame(50))
        tracker.init(seeded, Rect(35, 85, 30, 30))
        val empty = use(Image.blank(200, 200, Scalar.Black))
        assertEquals(tracker.update(empty), None)
      .get

  test("update on a closed tracker that was never initialised throws IllegalStateException"):
    val tracker = Tracker.create(TrackerKind.Kcf).orFail
    tracker.close()
    Using.resource(frame(50)): f0 =>
      intercept[IllegalStateException](tracker.update(f0)): Unit

  test("ObjectTracker keeps a stable id for each object across frames"):
    val t = ObjectTracker.create()
    try
      val a = Rect(10, 10, 20, 20)
      val b = Rect(120, 120, 20, 20)
      val first = t.update(Seq(a, b))
      assertEquals(first.map(_.id).toSet, Set(0, 1))
      assertEquals(t.count, 2)
      // Both objects shift a little; identities must carry over, no new tracks.
      val second = t.update(Seq(Rect(14, 10, 20, 20), Rect(124, 120, 20, 20)))
      assertEquals(second.map(_.id).toSet, Set(0, 1))
      assertEquals(t.count, 2, "no new objects appeared")
    finally t.close()

  test("ObjectTracker retires a lost track and counts a genuinely new one"):
    val t = ObjectTracker.create(maxAge = 0)
    try
      t.update(Seq(Rect(10, 10, 20, 20), Rect(120, 120, 20, 20))) // ids 0, 1
      assertEquals(t.count, 2)
      // Only the first object remains; the second is unseen and, with maxAge 0, retired at once.
      val kept = t.update(Seq(Rect(12, 10, 20, 20)))
      assertEquals(kept.map(_.id).toSet, Set(0))
      // A brand-new object far from anything gets a fresh id, bumping the running count.
      val withNew = t.update(Seq(Rect(12, 10, 20, 20), Rect(180, 20, 15, 15)))
      assert(withNew.exists(_.id == 2), s"a new object should get id 2, got ${withNew.map(_.id)}")
      assertEquals(t.count, 3)
    finally t.close()

  test("ObjectTracker at iouThreshold 0 still needs some overlap to link a detection to a track"):
    val t = ObjectTracker.create(iouThreshold = 0.0)
    try
      val first = t.update(Seq(Rect(0, 0, 10, 10)))
      val second = t.update(Seq(Rect(500, 500, 10, 10)))
      assertNotEquals(second.map(_.id), first.map(_.id))
      assertEquals(t.count, 2)
    finally t.close()

  test("ObjectTracker spawns a new track when the overlap is below iouThreshold"):
    // Rect(0, 0, 10, 10) and Rect(5, 0, 10, 10) overlap with IoU 1/3.
    Using.resource(ObjectTracker.create(iouThreshold = 0.5)): t =>
      val first = t.update(Seq(Rect(0, 0, 10, 10)))
      val second = t.update(Seq(Rect(5, 0, 10, 10)))
      assertNotEquals(second.map(_.id), first.map(_.id))
      assertEquals(t.count, 2)

  test("ObjectTracker keeps the id when the overlap clears iouThreshold"):
    Using.resource(ObjectTracker.create(iouThreshold = 0.3)): t =>
      val first = t.update(Seq(Rect(0, 0, 10, 10)))
      val second = t.update(Seq(Rect(5, 0, 10, 10)))
      assertEquals(second.map(_.id), first.map(_.id))
      assertEquals(t.count, 1)

  test("ObjectTracker breaks equal-IoU ties by track then detection order"):
    val tracker = ObjectTracker.create()
    try
      val seed = Rect(10, 10, 20, 20)
      tracker.update(Seq(seed, seed)): Unit
      val left = Rect(8, 10, 20, 20)
      val right = Rect(12, 10, 20, 20)
      assertEquals(
        tracker.update(Seq(left, right)),
        Seq(ObjectTrack(0, left, 2, 1), ObjectTrack(1, right, 2, 1))
      )
      assertEquals(tracker.count, 2)
    finally tracker.close()

  test("ObjectTracker retains prediction progress when detection access fails"):
    val tracker = ObjectTracker.create()
    try
      val seed = Rect(10, 10, 20, 20)
      tracker.update(Seq(seed)): Unit
      val failure = RuntimeException("detection unavailable")
      val broken = new IndexedSeq[Rect]:
        def length: Int = 1
        def apply(index: Int): Rect = throw failure
      assert(intercept[RuntimeException](tracker.update(broken)) eq failure)
      assertEquals(tracker.count, 1)
      assertEquals(tracker.update(Seq(seed)), Seq(ObjectTrack(0, seed, 2, 2)))
    finally tracker.close()

  test("drawTracks outlines each box in place, keeps the frame size and leaves far pixels alone"):
    Using.resource(frame(50)): source =>
      val edgeBefore = source.mat.get(100, 35) // left edge of the box, mid-height
      val farBefore = source.mat.get(180, 180)
      val box = ObjectTrack(3, Rect(35, 85, 30, 30), hits = 5, age = 5)
      Using.resource(source.drawTracks(Seq(box))): annotated =>
        assertEquals((annotated.width, annotated.height), (200, 200))
        val edgeAfter = annotated.mat.get(100, 35)
        assert(!edgeBefore.sameElements(edgeAfter), s"box edge stayed ${edgeBefore.mkString(",")}")
        val farAfter = annotated.mat.get(180, 180)
        assert(farBefore.sameElements(farAfter), s"far pixel changed to ${farAfter.mkString(",")}")

  private val genRect: Gen[Rect] =
    for
      x <- Gen.choose(-20, 20)
      y <- Gen.choose(-20, 20)
      w <- Gen.choose(0, 30)
      h <- Gen.choose(0, 30)
    yield Rect(x, y, w, h)

  property(
    "iou is symmetric, within [0, 1], 1 for a non-empty box against itself, and matches a pixel-count oracle"
  ):
    forAll(genRect, genRect): (a, b) =>
      val i = ObjectTracker.iou(a, b)
      val pixelsA = Rects.pixels(a)
      val pixelsB = Rects.pixels(b)
      val inter = (pixelsA intersect pixelsB).size.toDouble
      val union = (pixelsA union pixelsB).size.toDouble
      val expected = if union == 0 then 0.0 else inter / union
      i == ObjectTracker.iou(b, a)
      && i >= 0 && i <= 1
      && math.abs(i - expected) < 1e-12
      && (a.area == 0 || ObjectTracker.iou(a, a) == 1.0)

  test("a fresh Kalman predicts its initial point and a matching correction leaves it there"):
    val k = Kalman.point(Point(10, 20))
    try
      // Zero initial velocity, so the first prediction is the seed itself. A statePost laid out as
      // (x, 0, y, 0) instead of (x, y, vx, vy) would read back as (30, 0) here, not (10, 20).
      val p = k.predict()
      assertEqualsDouble(p.x, 10.0, 1e-4)
      assertEqualsDouble(p.y, 20.0, 1e-4)
      val c = k.correct(Point(10, 20))
      assertEqualsDouble(c.x, 10.0, 1e-4)
      assertEqualsDouble(c.y, 20.0, 1e-4)
    finally k.close()

  test(
    "a closed Kalman throws IllegalStateException instead of touching freed memory, and close is idempotent"
  ):
    val k = Kalman.point(Point(10, 20))
    k.close()
    k.close()
    intercept[IllegalStateException](k.predict()): Unit
    intercept[IllegalStateException](k.correct(Point(10, 20))): Unit

  test("ObjectTracker withholds a track until minHits and then reports the raw detection with hits and age"):
    val t = ObjectTracker.create(minHits = 2)
    try
      val a = Rect(10, 10, 20, 20)
      val a2 = Rect(12, 10, 20, 20)
      assertEquals(t.update(Seq(a)), Seq.empty)
      assertEquals(t.count, 1, "the track exists even while unconfirmed")
      // The box is a2 itself, not the Kalman-smoothed one: the report is the detection, the filter only
      // steers association.
      assertEquals(t.update(Seq(a2)), Seq(ObjectTrack(0, a2, hits = 2, age = 1)))
    finally t.close()

  test(
    "ObjectTracker coasts a track through an unseen frame under maxAge and re-associates without a new id"
  ):
    val t = ObjectTracker.create(maxAge = 1)
    try
      val a = Rect(10, 10, 20, 20)
      t.update(Seq(a)): Unit
      assertEquals(t.update(Seq.empty), Seq.empty, "an unseen track is not reported")
      assertEquals(t.update(Seq(a)).map(_.id), Seq(0))
      assertEquals(t.count, 1, "the coasted track was re-used, not replaced")
    finally t.close()

  test("ObjectTracker.create rejects an IoU threshold outside [0, 1] and a negative maxAge"):
    rejects("iouThreshold must be in [0, 1]")(ObjectTracker.create(iouThreshold = 1.5))
    rejects("iouThreshold must be in [0, 1], got -0.1")(ObjectTracker.create(iouThreshold = -0.1))
    rejects("iouThreshold must be in [0, 1], got NaN")(ObjectTracker.create(iouThreshold = Double.NaN))
    rejects("maxAge cannot be negative")(ObjectTracker.create(maxAge = -1))

  test("ObjectTracker.create rejects a minHits below 1 — a track must be hit before it confirms"):
    rejects("minHits must be at least 1")(ObjectTracker.create(minHits = 0))
    rejects("minHits must be at least 1")(ObjectTracker.create(minHits = -1))

  test("ObjectTracker.update after close is an IllegalStateException, not a native leak"):
    val t = ObjectTracker.create()
    t.update(Seq(Rect(10, 10, 20, 20))): Unit
    t.close()
    val e = intercept[IllegalStateException](t.update(Seq(Rect(10, 10, 20, 20))))
    assert(e.getMessage.contains("already been closed"), e.getMessage)
    assertEquals(t.count, 1, "a closed tracker must not spawn new tracks")

  test("ObjectTracker.close is idempotent"):
    val t = ObjectTracker.create()
    t.update(Seq(Rect(10, 10, 20, 20))): Unit
    t.close()
    t.close() // second close must not throw

  test("Tracker.update before init is an IllegalArgumentException, not a native call"):
    Using
      .Manager: use =>
        val fresh = use(Tracker.create(TrackerKind.Csrt).orFail)
        val f0 = use(frame(50))
        intercept[IllegalArgumentException](fresh.update(f0)): Unit
      .get

  test("Tracker.update after close is an IllegalStateException"):
    Using
      .Manager: use =>
        // Close is idempotent, so the manager's close only matters if init throws before the explicit one.
        val t = use(Tracker.create(TrackerKind.Csrt).orFail)
        val f0 = use(frame(50))
        t.init(f0, Rect(35, 85, 30, 30))
        t.close()
        intercept[IllegalStateException](t.update(f0)): Unit
      .get

  test("Tracker.init after close is an IllegalStateException"):
    Using
      .Manager: use =>
        val t = use(Tracker.create(TrackerKind.Csrt).orFail)
        val f0 = use(frame(50))
        t.close()
        intercept[IllegalStateException](t.init(f0, Rect(35, 85, 30, 30))): Unit
      .get

  test("ObjectTracker.close waits for an in-flight update, which leaves the tracker closed"):
    val tracker = ObjectTracker.create()
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val closeDone = CountDownLatch(1)
    // Holds the update inside the tracker, between its closed check and its exit, until `release` opens.
    // No munit assert on this thread: munit evaluates assertion conditions while locking the suite, so a
    // blocking condition here would stall the test thread's own assertions.
    val blocking = new IndexedSeq[Rect]:
      def length: Int = 1
      def apply(index: Int): Rect =
        entered.countDown()
        if !release.await(5, TimeUnit.SECONDS) then
          throw IllegalStateException("the test never released the update")
        Rect(10, 10, 20, 20)
    val updater = Thread(() => tracker.update(blocking): Unit)
    val closer = Thread: () =>
      tracker.close()
      closeDone.countDown()
    try
      updater.start()
      assert(entered.await(5, TimeUnit.SECONDS), "the update never reached the detections")
      closer.start()
      assert(!closeDone.await(100, TimeUnit.MILLISECONDS), "close must wait for the in-flight update")
    finally release.countDown()
    updater.join(5000)
    closer.join(5000)
    assert(!updater.isAlive && !closer.isAlive, "update and close should both finish once released")
    assertEquals(closeDone.getCount, 0L)
    intercept[IllegalStateException](tracker.update(Seq(Rect(10, 10, 20, 20)))): Unit

  test("every TrackerKind constructs and keeps an unchanged object on a still frame"):
    val box = Rect(35, 85, 30, 30)
    for kind <- TrackerKind.values do
      Using
        .Manager: use =>
          val tr = use(Tracker.create(kind).orFail)
          val f0 = use(frame(50))
          val f1 = use(frame(50))
          tr.init(f0, box)
          val out = tr.update(f1).orFail(s"$kind lost an unchanged object")
          assert(ObjectTracker.iou(out, box) > 0.5, s"$kind drifted to $out")
        .get

  test("Tracker.init rejects a box whose far edge overflows Int instead of handing it to native code"):
    // Probed in isolation (scratch, not here): CSRT SIGSEGVs the JVM on such a box, KCF and MIL hit a native
    // assertion. A Rect admits Int.MaxValue extents, so the far edge must be checked in Long arithmetic.
    for kind <- TrackerKind.values do
      Using
        .Manager: use =>
          val tr = use(Tracker.create(kind).orFail)
          val f0 = use(frame(50))
          for box <- Seq(
              Rect(Int.MaxValue, 0, 1, 1),
              Rect(0, Int.MaxValue, 1, 1),
              Rect(1, 0, Int.MaxValue, 1)
            )
          do
            val e = intercept[IllegalArgumentException](tr.init(f0, box))
            assert(e.getMessage.contains("Tracker.init"), s"$kind: ${e.getMessage}")
          // The precondition consumed nothing: the tracker and the frame are still usable afterwards.
          tr.init(f0, Rect(35, 85, 30, 30))
          assert(tr.update(f0).isDefined, s"$kind should still track after the rejected boxes")
        .get

  test("Tracker.init rejects a box under 5 px for MIL instead of hanging in native code"):
    Using
      .Manager: use =>
        val created = Tracker.create(TrackerKind.Mil)
        assume(created.isRight, s"no MIL tracker in this build: $created")
        val tr = use(created.orFail)
        val f0 = use(frame(50))
        for box <- Seq(Rect(10, 10, 4, 4), Rect(10, 10, 30, 4), Rect(10, 10, 4, 30)) do
          val e = intercept[IllegalArgumentException](tr.init(f0, box))
          assert(e.getMessage.contains("MIL needs a box"), e.getMessage)
        tr.init(f0, Rect(35, 85, 30, 30))
        assert(tr.update(f0).isDefined, "MIL should still track after the rejected boxes")
      .get
