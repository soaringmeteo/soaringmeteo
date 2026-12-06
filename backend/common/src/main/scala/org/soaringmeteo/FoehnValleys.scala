package org.soaringmeteo

import io.circe.{Codec, Decoder, Encoder, Json}
import io.circe.parser.parse
import org.locationtech.jts.geom.{Coordinate, Envelope}
import org.locationtech.jts.index.strtree.STRtree
import org.slf4j.LoggerFactory
import squants.motion.{MetersPerSecond, Pascals, Pressure, Velocity}
import squants.space.{Angle, Degrees, Kilometers, Length}

import scala.collection.mutable
import scala.jdk.CollectionConverters._

/**
 * Foehn index (WRF only): 10 m wind speed, gated by the angle between the wind and the
 * nearest foehn flow line of `frontend/src/data/foehn-valleys.geojson` (within `corridor`)
 * and by the cross-Alpine pressure difference.
 */
object FoehnValleys {

  private val logger = LoggerFactory.getLogger(getClass)

  // --- Tuning
  val corridor: Length        = Kilometers(5)   // grid cells farther from any flow line get no value
  val sampleSpacing: Length   = Kilometers(1.5) // densification of the digitised lines
  val speedMin: Velocity      = MetersPerSecond(2) // wind-speed ramp start
  val speedFull: Velocity     = MetersPerSecond(6) // wind-speed ramp saturation
  val directionFull: Angle    = Degrees(30)     // direction gate is 1 up to this angle between wind and line
  val directionZero: Angle    = Degrees(60)     // direction gate is 0 from this angle
  val pressureMin: Pressure   = Pascals(200)    // 2 hPa, pressure ramp start
  val pressureFull: Pressure  = Pascals(600)    // 6 hPa, pressure ramp saturation

  private val GeoJsonResource = "/foehn-valleys.geojson"

  // MSLP reference points (latitude, longitude) of the cross-Alpine pressure difference
  private val lugano = (46.00, 8.96)
  private val zurich = (47.38, 8.57)

  /** Direction of the foehn flow carried by a line */
  sealed trait Direction
  object Direction {
    case object South extends Direction
    case object North extends Direction

    val jsonCodec: Codec[Direction] = Codec.from(
      Decoder.decodeString.emap {
        case "south" => Right(South)
        case "north" => Right(North)
        case other   => Left(s"Invalid foehn direction: $other")
      },
      Encoder.encodeString.contramap {
        case South => "south"
        case North => "north"
      }
    )

    /** Direction of the foehn driven by a cross-Alpine pressure difference, if any */
    def drivenBy(pressureDifference: Option[Pressure]): Option[Direction] =
      pressureDifference.collect {
        case dp if dp.toPascals > 0 => South
        case dp if dp.toPascals < 0 => North
      }
  }

  /** A densified point of a foehn flow line, with the local flow direction */
  private[soaringmeteo] case class Sample(
    valleyId: String,
    latitude: Double,
    longitude: Double,
    east: Double,  // unit vector, positive eastward
    north: Double, // unit vector, positive northward
    direction: Direction
  )

  private[soaringmeteo] case class Valley(
    id: String,
    direction: Direction,
    samples: IndexedSeq[Sample]
  )

  /** Similarity between the model wind and one foehn flow line at one hour */
  case class ValleyScore(
    id: String,
    direction: Direction,
    similarity: Double,
    index: Double,
    pressureDifference: Option[Pressure] // MSLP(Lugano) − MSLP(Zurich), if available
  )

  /** Nearest sample of each direction within `corridor` of a grid point */
  private case class CellTemplates(south: Option[Sample], north: Option[Sample]) {
    def isEmpty: Boolean = south.isEmpty && north.isEmpty
    def apply(direction: Direction): Option[Sample] =
      direction match {
        case Direction.South => south
        case Direction.North => north
      }
  }

  /**
   * Foehn diagnostics over a model grid. The geometry (nearest flow lines of each grid
   * point, grid points of each flow line, pressure reference points) is computed once,
   * then the index is evaluated hour by hour while the forecasts are built, so that the
   * grid of forecasts does not have to be copied.
   *
   * @param coordinates   Latitude/longitude of each grid point, indexed by x (west → east)
   *                      and y (north → south) like the forecasts
   * @param mslpAvailable Whether the MSLP is available at a grid point (the WRF
   *                      post-processing writes 0 above about 800 m)
   */
  class Grid(coordinates: IndexedSeq[IndexedSeq[Point]], mslpAvailable: (Int, Int) => Boolean) {

    private val width = coordinates.size
    private val height = coordinates.head.size
    private val referenceLatitude = coordinates.iterator.flatten.map(_.latitude.doubleValue).sum / (width * height)
    private val projection = FlatEarth.Projection(referenceLatitude)
    private val projected: Array[Array[Coordinate]] =
      Array.tabulate(width, height) { (x, y) =>
        val point = coordinates(x)(y)
        projection.project(point.latitude.doubleValue, point.longitude.doubleValue)
      }

    private val templates: Array[Array[CellTemplates]] = {
      val sampleIndex = new SpatialIndex(allSamples, (sample: Sample) => projection.project(sample.latitude, sample.longitude))
      Array.tabulate(width, height) { (x, y) =>
        nearestTemplates(projected(x)(y), sampleIndex)
      }
    }

    // Valleys with at least one sample inside (or close to) the domain are exposed to the frontend.
    private val scoredValleys: IndexedSeq[(Valley, IndexedSeq[Option[(Int, Int)]])] = {
      val gridIndex = new SpatialIndex(
        for (x <- 0 until width; y <- 0 until height) yield (x, y),
        (cell: (Int, Int)) => projected(cell._1)(cell._2)
      )
      valleys.flatMap { valley =>
        val cellsBySample = valley.samples.map { sample =>
          gridIndex.within(projection.project(sample.latitude, sample.longitude), corridor).minByOption(_._2).map(_._1)
        }
        if (cellsBySample.exists(_.nonEmpty)) Some((valley, cellsBySample)) else None
      }
    }

    private val stationPoints: Option[(Seq[(Int, Int)], Seq[(Int, Int)])] =
      for {
        south <- pointsAround(lugano, coordinates, mslpAvailable)
        north <- pointsAround(zurich, coordinates, mslpAvailable)
      } yield (south, north)

    /**
     * MSLP(Lugano) − MSLP(Zurich) at one hour, or `None` if there is no grid point with
     * MSLP data around Lugano or Zurich.
     *
     * @param mslp MSLP at a grid point
     */
    def pressureDifference(mslp: (Int, Int) => Pressure): Option[Pressure] = {
      def mean(points: Seq[(Int, Int)]): Pressure =
        points.map { case (x, y) => mslp(x, y) }.reduce(_ + _) / points.size.toDouble
      stationPoints.map { case (south, north) => mean(south) - mean(north) }
    }

    /**
     * Foehn index (0–100) at a grid point, computed with the nearest flow line of the foehn
     * direction driven by the pressure difference. The index is 0 when only lines of the
     * other direction are nearby (or when the pressure difference is unavailable), and
     * `None` when the point is not within `corridor` of any flow line.
     */
    def foehnIndex(x: Int, y: Int, surfaceWind: Wind, pressureDifference: Option[Pressure]): Option[Int] = {
      val cellTemplates = templates(x)(y)
      Option.unless(cellTemplates.isEmpty) {
        Direction.drivenBy(pressureDifference)
          .flatMap(cellTemplates(_))
          .fold(0) { sample =>
            val index = pressureGatedIndex(similarityAt(surfaceWind, sample), sample.direction, pressureDifference)
            (index * 100).round.toInt
          }
      }
    }

    /**
     * Score of every valley of the domain at one hour.
     *
     * @param surfaceWind 10 m wind at a grid point
     */
    def valleyScores(surfaceWind: (Int, Int) => Wind, pressureDifference: Option[Pressure]): IndexedSeq[ValleyScore] =
      scoredValleys.map { case (valley, cellsBySample) =>
        scoreValley(valley, cellsBySample, surfaceWind, pressureDifference)
      }

  }

  private def scoreValley(
    valley: Valley,
    cellsBySample: IndexedSeq[Option[(Int, Int)]],
    surfaceWind: (Int, Int) => Wind,
    pressureDifference: Option[Pressure]
  ): ValleyScore = {
    val similarities =
      cellsBySample
        .zipWithIndex
        .collect {
          case (Some((x, y)), i) => similarityAt(surfaceWind(x, y), valley.samples(i))
        }
    val similarity = if (similarities.isEmpty) 0.0 else similarities.sum / similarities.size
    val index = pressureGatedIndex(similarity, valley.direction, pressureDifference)
    ValleyScore(valley.id, valley.direction, similarity, index, pressureDifference)
  }

  /** Grid points with `valid` data within 20 km of `station`, extending the search up to 150 km */
  private def pointsAround(
    station: (Double, Double),
    coordinates: IndexedSeq[IndexedSeq[Point]],
    valid: (Int, Int) => Boolean
  ): Option[Seq[(Int, Int)]] = {
    val (latitude, longitude) = station
    val maxRadius = Kilometers(150)
    val distances =
      for {
        x <- coordinates.indices
        y <- coordinates(x).indices
        point = coordinates(x)(y)
        distance = FlatEarth.distance(point.latitude.doubleValue, point.longitude.doubleValue, latitude, longitude, latitude)
        if distance <= maxRadius && valid(x, y)
      } yield ((x, y), distance)
    LazyList.iterate(Kilometers(20))(_ + Kilometers(10)).takeWhile(_ <= maxRadius)
      .map(radius => distances.collect { case (point, distance) if distance <= radius => point })
      .find(_.sizeIs >= 3)
  }

  private def nearestTemplates(position: Coordinate, sampleIndex: SpatialIndex[Sample]): CellTemplates = {
    val nearby = sampleIndex.within(position, corridor)
    def closest(direction: Direction): Option[Sample] =
      nearby.filter(_._1.direction == direction).minByOption(_._2).map(_._1)
    CellTemplates(closest(Direction.South), closest(Direction.North))
  }

  /** The pressure-gated index, only when the line has the direction driven by the pressure difference */
  private[soaringmeteo] def pressureGatedIndex(
    similarity: Double,
    direction: Direction,
    pressureDifference: Option[Pressure]
  ): Double =
    pressureDifference match {
      case Some(dp) if Direction.drivenBy(pressureDifference).contains(direction) =>
        similarity * ramp(pressureMin.toPascals, pressureFull.toPascals, dp.abs.toPascals)
      case _ => 0.0
    }

  private def similarityAt(surfaceWind: Wind, sample: Sample): Double =
    windSimilarity(sample, surfaceWind.u.toMetersPerSecond, surfaceWind.v.toMetersPerSecond)

  /**
   * Wind-speed ramp times the gate on the angle between the wind and the flow line tangent.
   *
   * @param u Eastward wind component, in m/s
   * @param v Northward wind component, in m/s
   */
  private[soaringmeteo] def windSimilarity(sample: Sample, u: Double, v: Double): Double = {
    val speed = math.hypot(u, v)
    if (speed < 1e-9) 0.0
    else {
      val cosine = math.max(-1.0, math.min(1.0, (u * sample.east + v * sample.north) / speed))
      val angle = math.toDegrees(math.acos(cosine))
      ramp(speedMin.toMetersPerSecond, speedFull.toMetersPerSecond, speed) *
        (1 - ramp(directionFull.toDegrees, directionZero.toDegrees, angle))
    }
  }

  /** Linear 0–1 transition between `from` and `to` */
  private def ramp(from: Double, to: Double, value: Double): Double =
    math.max(0.0, math.min(1.0, (value - from) / (to - from)))

  /** R-tree of items located by their projected position (see [[FlatEarth.Projection]]) */
  private class SpatialIndex[A](items: Iterable[A], position: A => Coordinate) {
    private val tree = new STRtree()
    items.foreach(item => tree.insert(new Envelope(position(item)), item))

    /** Items within `radius` of `center`, with their distance in meters */
    def within(center: Coordinate, radius: Length): Seq[(A, Double)] = {
      val radiusMeters = radius.toMeters
      val envelope = new Envelope(center)
      envelope.expandBy(radiusMeters)
      tree.query(envelope).asScala.toSeq
        .map { item =>
          val a = item.asInstanceOf[A]
          (a, position(a).distance(center))
        }
        .filter(_._2 <= radiusMeters)
    }
  }

  private[soaringmeteo] lazy val valleys: IndexedSeq[Valley] = loadValleys()

  private[soaringmeteo] lazy val allSamples: IndexedSeq[Sample] =
    valleys.flatMap(_.samples)

  private def loadValleys(): IndexedSeq[Valley] = {
    val json = parse(readResource(GeoJsonResource)).fold(
      error => throw new IllegalStateException(s"Unable to parse $GeoJsonResource: ${error.getMessage}"),
      identity
    )
    val features = json.hcursor.downField("features").as[Vector[Json]].getOrElse(Vector.empty)
    val loaded = features.flatMap { feature =>
      val cursor = feature.hcursor
      val properties = cursor.downField("properties")
      for {
        id <- properties.get[String]("id").toOption
        direction <- properties.get[Direction]("foehn")(Direction.jsonCodec).toOption
        coordinates <- cursor.downField("geometry").downField("coordinates").as[Vector[Vector[Double]]].toOption
        if coordinates.sizeIs >= 2
      } yield Valley(id, direction, densify(id, coordinates, direction))
    }
    logger.info(s"Loaded ${loaded.size} foehn valleys (${loaded.map(_.samples.size).sum} densified samples)")
    loaded
  }

  private def readResource(path: String): String = {
    val stream = Option(getClass.getResourceAsStream(path)).getOrElse {
      throw new IllegalStateException(s"Missing resource $path")
    }
    try scala.io.Source.fromInputStream(stream, "UTF-8").mkString
    finally stream.close()
  }

  private def densify(
    valleyId: String,
    coordinates: IndexedSeq[Vector[Double]],
    direction: Direction
  ): IndexedSeq[Sample] = {
    val points = coordinates.map(coordinate => (coordinate(1), coordinate(0))) // (latitude, longitude)
    val samples = mutable.ArrayBuffer.empty[Sample]

    def unitDirection(from: (Double, Double), to: (Double, Double)): Option[(Double, Double)] = {
      val meanLatitude = (from._1 + to._1) / 2
      val east = (to._2 - from._2) * math.cos(math.toRadians(meanLatitude))
      val north = to._1 - from._1
      val norm = math.hypot(east, north)
      Option.when(norm > 0)((east / norm, north / norm))
    }

    def addSample(latitude: Double, longitude: Double, unit: (Double, Double)): Unit =
      samples += Sample(valleyId, latitude, longitude, unit._1, unit._2, direction)

    for (i <- 0 until points.size - 1) {
      val from = points(i)
      val to = points(i + 1)
      val segmentLength = FlatEarth.distance(from._1, from._2, to._1, to._2, (from._1 + to._1) / 2)
      if (segmentLength.toMeters > 0) {
        unitDirection(from, to).foreach { unit =>
          val sampleCount = math.max(1, math.ceil(segmentLength / sampleSpacing).toInt)
          for (j <- 0 until sampleCount) {
            val q = j.toDouble / sampleCount
            addSample(
              from._1 + q * (to._1 - from._1),
              from._2 + q * (to._2 - from._2),
              unit
            )
          }
        }
      }
    }
    // The final point is the arrow tip and is useful for scoring the downstream end of the valley.
    if (points.sizeIs >= 2) {
      unitDirection(points(points.size - 2), points.last).foreach(unit =>
        addSample(points.last._1, points.last._2, unit)
      )
    }
    samples.toIndexedSeq
  }

  /** JSON document consumed by the frontend (`foehn-valleys.json`), one entry per valley */
  def toJson(scoresByHour: IndexedSeq[IndexedSeq[ValleyScore]]): Json = {
    val firstHour = scoresByHour.headOption.getOrElse(IndexedSeq.empty)
    val valleysJson =
      firstHour.zipWithIndex.map { case (first, i) =>
        Json.obj(
          "id" -> Json.fromString(first.id),
          "foehn" -> Direction.jsonCodec(first.direction),
          "hours" -> Json.arr(
            scoresByHour.map { hour =>
              val score = hour(i)
              Json.obj(
                "s" -> permille(score.similarity),
                "i" -> permille(score.index),
                "dp" -> score.pressureDifference.fold(Json.Null)(dp => Json.fromInt((dp.toPascals / 10).round.toInt)) // tenths of hPa
              )
            }: _*
          )
        )
      }
    Json.obj("valleys" -> Json.arr(valleysJson: _*))
  }

  private def permille(value: Double): Json =
    if (java.lang.Double.isFinite(value)) Json.fromInt((value * 1000).round.toInt) else Json.Null

}
