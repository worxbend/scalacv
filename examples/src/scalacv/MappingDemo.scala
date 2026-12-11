package scalacv

import scala.util.{Random, Using}

import scalacv.vision.*

/** SLAM mapping helpers, headless: detect a loop closure over revisited places, and accumulate an occupancy
  * grid from range observations.
  */
@main def mappingDemo(): Unit =
  OpenCv.load()

  def place(seed: Int): Image =
    val rnd = Random(seed)
    val blocks = Seq.fill(7)(
      Rect(10 + rnd.nextInt(170), 10 + rnd.nextInt(130), 18 + rnd.nextInt(16), 18 + rnd.nextInt(16))
    )
    Image.blank(220, 180, Scalar(30, 30, 30)).drawRects(blocks, Scalar.White, Thickness.Filled)

  Using.resource(LoopDetector(minMatches = 25, recentExclusion = 2)): loops =>
    for s <- 1 to 5 do Using.resource(place(s))(loops.process)
    Using.resource(place(1)): revisit =>
      loops.detect(revisit) match
        case Some(lc) =>
          val scorePercent = (lc.score * 100).round
          println(s"loop closed to keyframe ${lc.keyframe}: ${lc.matches} matches (score $scorePercent%)")
        case None => println("no loop closure")

  // Build an occupancy grid from two range readings taken at the origin.
  val grid = OccupancyGrid(cols = 60, rows = 60, resolution = 0.1)
  grid.observe(Point(0, 0), Point(2.0, 0)) // obstacle 2m ahead
  grid.observe(Point(0, 0), Point(0, 1.5)) // obstacle 1.5m to the side
  val ahead = grid.isOccupied(Point(2.0, 0))
  val free = !grid.isOccupied(Point(1.0, 0))
  println(s"occupancy: obstacle ahead=$ahead, path at 1m free=$free")
  println("OK")
