package org.soaringmeteo

import FoehnValleys.{Direction, ValleyScore, allSamples, pressureGatedIndex, valleys, windSimilarity}
import squants.motion.{MetersPerSecond, Pascals, Pressure}
import verify.BasicTestSuite

object FoehnValleysTestSuite extends BasicTestSuite {

  test("the digitised foehn valleys are loaded from the shared resource") {
    assert(valleys.size == 83)
    assert(allSamples.nonEmpty)
    assert(valleys.count(_.direction == Direction.South) == 65)
    assert(valleys.count(_.direction == Direction.North) == 18)
    assert(valleys.flatMap(_.samples).forall(_.valleyId.nonEmpty))
  }

  test("south foehn lines flow northward and north foehn lines flow southward") {
    val south = valleys.find(_.id == "S18").get
    val north = valleys.find(_.id == "N00").get
    assert(south.samples.head.north > 0)
    assert(north.samples.head.north < 0)
  }

  test("wind similarity is a wind-speed ramp times a direction gate") {
    val sample = valleys.find(_.id == "S18").get.samples.head
    def similarity(speed: Double, degrees: Double): Double = {
      val angle = math.toRadians(degrees)
      val east = sample.east * math.cos(angle) - sample.north * math.sin(angle)
      val north = sample.east * math.sin(angle) + sample.north * math.cos(angle)
      windSimilarity(sample, east * speed, north * speed)
    }
    assert(math.abs(similarity(10, 0) - 1.0) < 1e-9)
    assert(math.abs(similarity(10, 30) - 1.0) < 1e-9)
    assert(math.abs(similarity(4, 0) - 0.5) < 1e-9)
    assert(math.abs(similarity(10, 45) - 0.5) < 1e-9)
    assert(math.abs(similarity(4, 45) - 0.25) < 1e-9)
    assert(similarity(10, 60) < 1e-9)
    assert(similarity(15, 80) == 0.0)
    assert(similarity(2, 0) == 0.0)
    assert(similarity(10, 180) == 0.0)
    assert(similarity(0, 0) == 0.0)
  }

  test("the foehn direction follows the sign of the pressure difference") {
    assert(Direction.drivenBy(Some(Pascals(400))).contains(Direction.South))
    assert(Direction.drivenBy(Some(Pascals(-400))).contains(Direction.North))
    assert(Direction.drivenBy(Some(Pascals(0))).isEmpty)
    assert(Direction.drivenBy(None).isEmpty)
  }

  test("the pressure-gated helper zeroes a line that contradicts the pressure difference") {
    assert(math.abs(pressureGatedIndex(0.8, Direction.South, Some(Pascals(400))) - 0.4) < 1e-9)
    assert(pressureGatedIndex(0.8, Direction.South, Some(Pascals(-400))) == 0)
    assert(math.abs(pressureGatedIndex(0.8, Direction.North, Some(Pascals(-400))) - 0.4) < 1e-9)
    assert(pressureGatedIndex(0.8, Direction.North, Some(Pascals(400))) == 0)
    assert(pressureGatedIndex(0.8, Direction.South, None) == 0)
  }

  test("valley scores are encoded in per-mille units") {
    val json = FoehnValleys.toJson(IndexedSeq(IndexedSeq(
      ValleyScore("S18", Direction.South, similarity = 0.8, index = 0.6, pressureDifference = Some(Pascals(450)))
    )))
    val valley = json.hcursor.downField("valleys").downArray
    assert(valley.get[String]("id").contains("S18"))
    assert(valley.get[String]("foehn").contains("south"))
    assert(valley.downField("hours").downArray.get[Int]("s").contains(800))
    assert(valley.downField("hours").downArray.get[Int]("i").contains(600))
    assert(valley.downField("hours").downArray.get[Int]("dp").contains(45))
  }

  // Grid over the Lugano–Zurich region, x west → east, y north → south, with a 10 m/s northward wind
  private val latitudes = (0 until 33).map(i => 47.5 - i * 0.05)
  private val longitudes = (0 until 15).map(i => 8.4 + i * 0.05)
  private val coordinates = longitudes.map(lon => latitudes.map(lat => Point(BigDecimal(lat), BigDecimal(lon))))

  private case class Diagnosed(foehnIndices: IndexedSeq[Option[Int]], valleyScores: IndexedSeq[ValleyScore])

  // MSLP is `south` hPa south of 46.7° N and `north` hPa elsewhere
  private def diagnose(south: Double, north: Double): Diagnosed = {
    def mslp(x: Int, y: Int): Pressure = Pascals(100 * (if (coordinates(x)(y).latitude < 46.7) south else north))
    val wind = Wind(MetersPerSecond(0), MetersPerSecond(10))
    val grid = new FoehnValleys.Grid(coordinates, (x, y) => mslp(x, y).toPascals > 0)
    val pressureDifference = grid.pressureDifference(mslp)
    Diagnosed(
      for {
        x <- coordinates.indices
        y <- coordinates(x).indices
      } yield grid.foehnIndex(x, y, wind, pressureDifference),
      grid.valleyScores((_, _) => wind, pressureDifference)
    )
  }

  test("a south-to-north pressure difference keeps the index of south foehn lines") {
    val result = diagnose(south = 1010, north = 1004)
    val scores = result.valleyScores
    val south = scores.filter(_.direction == Direction.South)
    assert(south.exists(_.similarity > 0))
    assert(scores.forall(_.pressureDifference.exists(dp => math.abs(dp.toPascals - 600) < 1e-6)))
    assert(south.forall(score => math.abs(score.index - score.similarity) < 1e-9))
    assert(scores.filter(_.direction == Direction.North).forall(_.index == 0))
    val cells = result.foehnIndices.flatten
    assert(cells.exists(_ > 0))
    assert(cells.forall(index => index >= 0 && index <= 100))
  }

  test("a north-to-south pressure difference zeroes the index of south foehn lines") {
    val result = diagnose(south = 1004, north = 1010)
    val south = result.valleyScores.filter(_.direction == Direction.South)
    assert(south.exists(_.similarity > 0))
    assert(south.forall(_.index == 0))
    // The wind blows northward, so north foehn lines do not match either.
    // Cells near a flow line get 0, cells far from every line get no index.
    assert(result.foehnIndices.exists(_.isDefined))
    assert(result.foehnIndices.exists(_.isEmpty))
    assert(result.foehnIndices.flatten.forall(_ == 0))
  }

  test("a weak pressure difference reduces the index") {
    val south = diagnose(south = 1007, north = 1003).valleyScores.filter(_.direction == Direction.South)
    assert(south.exists(score => score.index > 0 && score.index < score.similarity))
  }

  test("the index is zero when the pressure difference is unavailable") {
    val result = diagnose(south = 0, north = 0)
    val scores = result.valleyScores
    assert(scores.forall(_.pressureDifference.isEmpty))
    assert(scores.forall(_.index == 0))
    assert(result.foehnIndices.flatten.forall(_ == 0))
  }

}
