package scalacv

import java.nio.charset.StandardCharsets

import scala.util.Random

/** The gate: each published module's compiled public surface must equal its committed `<module>/api.golden`.
  *
  * The renderer-invariant tests run against `core` as a representative surface (the renderer is the same for
  * every module); the per-module tests below gate `core`, `vision`, `graphs` and `zio` each against their own
  * golden.
  */
class PublicApiTest extends munit.FunSuite:

  test("the renderer retains method finality and generic bounds"):
    val dump = PublicApi.dump(Seq(classOf[ApiRendererFixture[?]]), "fixture")
    assert(dump.contains("A extends java.lang.Number"), dump)
    assert(dump.contains("final def value"), dump)

  test("the renderer does not trust a truncated generic signature"):
    // Scala 3 emits a generic signature for `useZIO` -- an extension method with its own type parameter --
    // that lists one parameter where the erased descriptor has two. The golden must record what Java sees.
    val holder = Class.forName("scalacv.zio.package$package$", false, classOf[Managed[?]].getClassLoader)
    val dump = PublicApi.dump(Seq(holder), "fixture")
    val line = dump.linesIterator.find(_.contains("def useZIO")).getOrElse(fail(s"no useZIO line in:\n$dump"))
    assert(line.contains("scalacv.Managed"), line)
    assert(line.contains("scala.Function1"), line)

  private val core = PublicApi.coreModule
  private lazy val coreDump: String = PublicApi.currentFor(core)

  test("the core dump covers the whole scalacv package"):
    val names = PublicApi.classesIn(core.classesDir).map(_.getName).toSet
    // A discovery bug -- wrong classes dir, wrong package filter -- shows up as an empty or tiny set,
    // and an empty set would otherwise make every other assertion here vacuously true.
    assert(names.size > 50, s"only ${names.size} scalacv classes discovered in core; discovery is broken")
    // Landmarks from three different files, so a single-file regression cannot hide.
    Seq("scalacv.Managed", "scalacv.CvError", "scalacv.Images$", "scalacv.Ops$package$").foreach: n =>
      assert(names.contains(n), s"$n missing from the dump; discovered: ${names.toVector.sorted.take(20)}")
    // The classes dir must be core's output, not the test module's.
    assert(
      !names.exists(_.endsWith("Test")),
      s"test classes leaked into the API dump: ${names.filter(_.endsWith("Test"))}"
    )

  test("the core dump is totally ordered"):
    // Falsifiable: reflection returns members in an unspecified order that is not alphabetical (javap
    // shows `productIterator` before `hashCode` before `x`), so dropping any `.sorted` breaks this.
    val lines = coreDump.linesIterator.toVector.dropWhile(_.startsWith("#"))
    val (headers, members) = lines.partition(l => !l.startsWith("  "))
    assertEquals(headers, headers.sorted, "class blocks are not sorted")
    assertEquals(headers.distinct, headers, "duplicate class blocks in the dump")

    // Member lines are sorted within each block; `extends`/`implements` are positional, not sorted.
    val blocks = lines.foldLeft(Vector(Vector.empty[String])): (acc, l) =>
      if l.startsWith("  ") then acc.init :+ (acc.last :+ l) else acc :+ Vector.empty
    val sortable = blocks.map(_.filterNot(l => l.startsWith("  extends ") || l.startsWith("  implements ")))
    sortable.foreach: ms =>
      assertEquals(ms, ms.sorted, s"members out of order: $ms")
      assertEquals(ms.distinct, ms, s"duplicate members: $ms")
    val checked = sortable.count(_.nonEmpty)
    assert(checked > 30, s"only $checked non-empty class blocks were order-checked")
    assert(members.nonEmpty)

  test("the core dump does not depend on class discovery order"):
    // The real non-determinism risk: a filesystem or jar walk that hands classes back in a different
    // order on another machine. A fixed seed keeps the test itself reproducible.
    val shuffled = Random(20260723L).shuffle(PublicApi.classesIn(core.classesDir).toVector)
    assertEquals(PublicApi.dump(shuffled, core.goldenLabel), coreDump)

  test("two independent core dumps are byte-identical"):
    val a = PublicApi.currentFor(core).getBytes(StandardCharsets.UTF_8)
    val b = PublicApi.currentFor(core).getBytes(StandardCharsets.UTF_8)
    assert(java.util.Arrays.equals(a, b), "the dump is not reproducible within a single JVM")

  // One gate per published module: core, vision, graphs and zio each against their own golden.
  PublicApi.modules.foreach: m =>
    test(s"the ${m.name} public API matches ${m.goldenLabel}"):
      val actual = PublicApi.currentFor(m)

      // No compiler-generated noise reaches any module's dump (same renderer, same filters as core).
      val offenders = actual.linesIterator
        .filter: line =>
          Seq("$anonfun", "$$anon$", "$lzy", "OFFSET$", "MODULE$", "$values", "$lessinit$greater")
            .exists(line.contains)
        .take(10)
        .toVector
      assert(offenders.isEmpty, s"non-deterministic or synthetic entries in the ${m.name} dump: $offenders")

      if PublicApi.regenerateRequested then
        val previous = PublicApi.readGolden(m.goldenPath)
        PublicApi.writeGolden(m.goldenPath, actual)
        println(s"[PublicApiTest] regenerated ${m.goldenPath}")
        // A regenerating run must never be able to produce a green build. If SCALACV_API_REGENERATE
        // were ever exported in a shell profile or a CI environment, a silently-passing regeneration
        // would disable this gate permanently -- which is precisely the failure it exists to catch.
        if !previous.contains(actual) then
          fail(
            s"regenerated ${m.goldenPath}. Re-run WITHOUT SCALACV_API_REGENERATE, and " +
              s"commit the diff after reading it:\n  git diff ${m.goldenLabel}"
          )
      else
        PublicApi.readGolden(m.goldenPath) match
          case None =>
            fail(
              s"${m.goldenPath} does not exist. Create it with:\n" +
                "  SCALACV_API_REGENERATE=1 ./mill core.test"
            )
          case Some(golden) if golden == actual => ()
          case Some(golden) =>
            fail(
              s"scalacv's ${m.name} public API no longer matches ${m.goldenLabel}.\n\n" +
                PublicApi.diff(golden, actual) +
                "\nIf every line above is an intended API change, regenerate and commit the result:\n" +
                "  SCALACV_API_REGENERATE=1 ./mill core.test\n" +
                s"  git diff ${m.goldenLabel}   # then read it\n" +
                "Otherwise the change is accidental -- fix the source, not the golden file."
            )
