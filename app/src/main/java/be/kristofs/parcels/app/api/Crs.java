package be.kristofs.parcels.app.api;

import org.jspecify.annotations.Nullable;

/** The coordinate reference system of request and response geometry ({@code ?crs=}). */
enum Crs {
  /** RFC 7946 GeoJSON: WGS84 longitude, latitude in degrees. The default. */
  WGS84("EPSG:4326", "<http://www.opengis.net/def/crs/OGC/1.3/CRS84>"),
  /** Belgian Lambert 2008 in metres, at most 3 decimals (the 1 mm grid). */
  LAMBERT_2008("EPSG:3812", "<http://www.opengis.net/def/crs/EPSG/0/3812>");

  private final String code;
  private final String contentCrs;

  Crs(String code, String contentCrs) {
    this.code = code;
    this.contentCrs = contentCrs;
  }

  /** The value of the {@code Content-Crs} response header. */
  String contentCrs() {
    return contentCrs;
  }

  /** Parses the {@code crs} query parameter; absent means WGS84, anything unknown is a 400. */
  static Crs of(@Nullable String value) {
    if (value == null) {
      return WGS84;
    }
    for (Crs crs : values()) {
      if (crs.code.equals(value)) {
        return crs;
      }
    }
    throw ApiProblem.badRequest("unknown crs '" + value + "'; use EPSG:4326 or EPSG:3812");
  }
}
