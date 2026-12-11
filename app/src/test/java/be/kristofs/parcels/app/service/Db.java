package be.kristofs.parcels.app.service;

import be.kristofs.parcels.core.geometry.CanonicalGrid;
import java.util.UUID;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Polygon;
import org.springframework.jdbc.core.JdbcTemplate;

/** Test shapes and independent native-SQL checks, bypassing JPA and the service. */
final class Db {

  static final double X0 = 650000;
  static final double Y0 = 670000;

  private final JdbcTemplate jdbc;

  Db(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** Axis-aligned rectangle from (x1, y1) to (x2, y2), offsets in metres from the origin. */
  static Polygon rect(double x1, double y1, double x2, double y2) {
    return CanonicalGrid.FACTORY.createPolygon(
        new Coordinate[] {
          new Coordinate(grid(X0 + x1), grid(Y0 + y1)),
          new Coordinate(grid(X0 + x2), grid(Y0 + y1)),
          new Coordinate(grid(X0 + x2), grid(Y0 + y2)),
          new Coordinate(grid(X0 + x1), grid(Y0 + y2)),
          new Coordinate(grid(X0 + x1), grid(Y0 + y1))
        });
  }

  private static double grid(double metres) {
    return Math.round(metres * 1000) / 1000.0;
  }

  UUID newDataset() {
    UUID id = UUID.randomUUID();
    jdbc.update("INSERT INTO dataset (id, name) VALUES (?, 'test')", id);
    return id;
  }

  long rows(UUID datasetId) {
    return count("SELECT count(*) FROM parcel WHERE dataset_id = ?", datasetId);
  }

  long activeRows(UUID datasetId) {
    return count(
        "SELECT count(*) FROM parcel WHERE dataset_id = ? AND status = 'active'", datasetId);
  }

  /** Exact integer-millimetre copy of a metre geometry, computed here from {@code geom}. */
  private static final String MM = "ST_SnapToGrid(ST_SetSRID(ST_Scale(%s, 1000, 1000), 0), 1)";

  /** Pairs of active parcels in the dataset whose interiors intersect. Must always be 0. */
  long activeOverlapPairs(UUID datasetId) {
    return count(
        """
        SELECT count(*) FROM parcel a JOIN parcel b
            ON a.dataset_id = b.dataset_id AND a.id < b.id
         WHERE a.dataset_id = ? AND a.status = 'active' AND b.status = 'active'
           AND ST_Intersects(mm(a.geom), mm(b.geom)) AND NOT ST_Touches(mm(a.geom), mm(b.geom))
        """
            .replace("mm(a.geom)", MM.formatted("a.geom"))
            .replace("mm(b.geom)", MM.formatted("b.geom")),
        datasetId);
  }

  /** True when the stored geometry of the parcel is exactly {@code expected}. */
  boolean storedEquals(UUID parcelId, Polygon expected) {
    Boolean same =
        jdbc.queryForObject(
            "SELECT ST_Equals(geom, ST_GeomFromText(?, 3812)) FROM parcel WHERE id = ?",
            Boolean.class,
            expected.toText(),
            parcelId);
    return Boolean.TRUE.equals(same);
  }

  private long count(String sql, Object... args) {
    Long n = jdbc.queryForObject(sql, Long.class, args);
    return n == null ? -1 : n;
  }
}
