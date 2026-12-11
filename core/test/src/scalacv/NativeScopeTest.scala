package scalacv

import scala.collection.mutable.ListBuffer

import scalacv.Rejects.rejects

/** The registry invariants of [[NativeScope]]: what it refuses to own, the order and idempotence of its
  * close, and the transaction commit that hands its handles back to the caller.
  */
class NativeScopeTest extends munit.FunSuite:

  test("owning into a closed scope is rejected"):
    given CountingRelease[String] = CountingRelease()
    val scope = NativeScope()
    scope.close()
    val handle = Managed("late")
    rejects("closed native scope")(scope.own(handle))
    handle.release()

  test("owning a spent handle is rejected"):
    given CountingRelease[String] = CountingRelease()
    val handle = Managed("spent")
    handle.release()
    val scope = NativeScope()
    Cleanup.releasingAfter(scope.close()):
      rejects("spent handle")(scope.own(handle))

  test("owning a handle that belongs to another scope is rejected"):
    given frees: CountingRelease[String] = CountingRelease()
    val first = NativeScope()
    val second = NativeScope()
    Cleanup.releasingAfter(Cleanup.releaseAll(Seq(first, second))(_.close())):
      val handle = first.own(Managed("shared"))
      rejects("another scope")(second.own(handle))
      assertEquals(second.size, 0)
    assertEquals(frees.count, 1, "the first scope still owns and frees the handle")

  test("owning the same handle twice registers it once"):
    given frees: CountingRelease[String] = CountingRelease()
    val scope = NativeScope()
    Cleanup.releasingAfter(scope.close()):
      val handle = Managed("twice")
      scope.own(handle)
      scope.own(handle)
      assertEquals(scope.size, 1)
    assertEquals(frees.count, 1)

  test("close releases in reverse acquisition order and a second close does nothing"):
    val released = ListBuffer.empty[String]
    given frees: CountingRelease[String] = CountingRelease(name => (released += name): Unit)
    val scope = NativeScope()
    Seq("a", "b", "c").foreach(name => scope.own(Managed(name)))
    scope.close()
    scope.close()
    assertEquals(released.toList, List("c", "b", "a"))
    assertEquals(frees.count, 3)
    assertEquals(scope.size, 0)

  test("a throwing release still releases the rest, the first failure wins and later ones are suppressed"):
    val released = ListBuffer.empty[String]
    given CountingRelease[String] = CountingRelease: name =>
      (released += name): Unit
      if name != "a" then throw RuntimeException(s"release $name failed")
    val scope = NativeScope()
    Seq("a", "b", "c").foreach(name => scope.own(Managed(name)))
    val failure = intercept[RuntimeException](scope.close())
    assertEquals(released.toList, List("c", "b", "a"), "every handle must be released despite failures")
    assertEquals(failure.getMessage, "release c failed")
    assertEquals(failure.getSuppressed.map(_.getMessage).toSeq, Seq("release b failed"))

  test("detachAll empties the scope and hands each handle back to be freed exactly once"):
    given frees: CountingRelease[String] = CountingRelease()
    val scope = NativeScope()
    val handle = scope.own(Managed("committed"))
    scope.detachAll()
    assertEquals(scope.size, 0)
    assertEquals(handle.region, None)
    scope.close()
    assertEquals(frees.count, 0, "closing the scope must not free a detached handle")
    handle.release()
    handle.release()
    assertEquals(frees.count, 1)
