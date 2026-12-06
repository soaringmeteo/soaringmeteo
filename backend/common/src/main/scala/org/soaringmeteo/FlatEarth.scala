package org.soaringmeteo

import org.locationtech.jts.geom.Coordinate
import squants.space.{Length, Meters}

/**
 * Local flat-earth (equirectangular) approximation: a degree of latitude is a constant
 * 111.2 km, and a degree of longitude is that length scaled by the cosine of a reference
 * latitude.
 *
 * Assumptions: the points are close to each other (up to a few hundred kilometres) and
 * close to the reference latitude, and away from the poles. Over the Alps, the error is
 * then well below 1 %, which is negligible compared to the resolution of the models.
 */
object FlatEarth {

  val metersPerDegreeLatitude: Double = 111_200.0

  /** Distance between two points, with longitudes scaled at `referenceLatitude` */
  def distance(
    latitude1: Double,
    longitude1: Double,
    latitude2: Double,
    longitude2: Double,
    referenceLatitude: Double
  ): Length =
    Meters(Projection(referenceLatitude).project(latitude1, longitude1).distance(
      Projection(referenceLatitude).project(latitude2, longitude2)
    ))

  /**
   * Projection of latitude/longitude to planar coordinates (x eastward, y northward, in
   * meters), with longitudes scaled at `referenceLatitude`. Euclidean distances between
   * projected points are flat-earth distances.
   */
  case class Projection(referenceLatitude: Double) {
    private val metersPerDegreeLongitude = metersPerDegreeLatitude * math.cos(math.toRadians(referenceLatitude))

    def project(latitude: Double, longitude: Double): Coordinate =
      new Coordinate(longitude * metersPerDegreeLongitude, latitude * metersPerDegreeLatitude)
  }

}
