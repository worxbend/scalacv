package scalacv

import scala.util.Using

import scalacv.Rejects.rejects
import scalacv.vision.*

/** Unit tests for [[Features]] — ORB detection and cross-image matching. The existing coverage in
  * NavigationTest is only a self-match; this adds detection, matching two *different* views of a scene, the
  * distance filter and ordering, and the empty-input guard.
  */
class FeaturesTest extends munit.FunSuite:

  override def beforeAll(): Unit = OpenCv.load()

  test("detect rejects a non-positive maxFeatures"):
    Using.resource(SyntheticScenes.fourBlocks(0, 0)): img =>
      rejects("maxFeatures must be positive, got 0")(Features.detect(img, 0))

  test("detect finds ORB features in a textured scene"):
    Using.Manager { use =>
      val img = use(SyntheticScenes.fourBlocks(0, 0))
      val d = use(Features.detect(img))
      assert(d.size > 0, "the textured scene should yield ORB keypoints")
      assert(!d.isEmpty)
      assert(
        d.points.forall(p => p.x >= 0 && p.x < 220 && p.y >= 0 && p.y < 180),
        "keypoints lie in the image"
      )
    }.get

  test("matches relates two shifted views, best first and within the distance bound"):
    Using.Manager { use =>
      val a = use(Features.detect(use(SyntheticScenes.fourBlocks(0, 0))))
      val b = use(Features.detect(use(SyntheticScenes.fourBlocks(5, 3))))
      val ms = Features.matches(a, b, maxDistance = 64f)
      assert(ms.nonEmpty, "two views of the same scene should share features")
      assert(
        ms.map(_.distance).sorted == ms.map(_.distance),
        "matches should be sorted best (smallest) first"
      )
      assert(ms.forall(_.distance <= 64f), "no match may exceed the distance bound")
      assert(
        ms.forall(m =>
          m.queryIndex >= 0 && m.queryIndex < a.size && m.trainIndex >= 0 && m.trainIndex < b.size
        ),
        "match indices should point into the two descriptor sets"
      )
    }.get

  test("a tighter maxDistance only keeps closer matches"):
    Using.Manager { use =>
      val a = use(Features.detect(use(SyntheticScenes.fourBlocks(0, 0))))
      val b = use(Features.detect(use(SyntheticScenes.fourBlocks(5, 3))))
      val loose = Features.matches(a, b, maxDistance = 64f)
      val tight = Features.matches(a, b, maxDistance = 16f)
      assert(tight.size <= loose.size, "a tighter bound cannot admit more matches")
      assert(tight.forall(_.distance <= 16f))
    }.get

  test("a self-match is exact and complete"):
    Using.Manager { use =>
      val a = use(Features.detect(use(SyntheticScenes.fourBlocks(0, 0))))
      val ms = Features.matches(a, a)
      assert(ms.nonEmpty)
      assert(
        ms.forall(_.distance == 0f),
        "with cross-check, each descriptor's mutual best is itself at distance 0"
      )
      assert(ms.forall(m => m.queryIndex == m.trainIndex), "self-match indices should line up")
    }.get

  test("matches is empty when a side has no descriptors"):
    // A flat fill has no corners, so ORB finds nothing — the guard returns an empty match set, no native call.
    Using.Manager { use =>
      val featured = use(Features.detect(use(SyntheticScenes.fourBlocks(0, 0))))
      val flat = use(Features.detect(use(Image.blank(220, 180, Scalar(30, 30, 30)))))
      assert(flat.isEmpty, "a flat image should yield no ORB features")
      assertEquals(Features.matches(featured, flat), Seq.empty)
      assertEquals(Features.matches(flat, featured), Seq.empty)
    }.get
