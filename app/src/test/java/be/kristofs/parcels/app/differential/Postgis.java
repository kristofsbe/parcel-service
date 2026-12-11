package be.kristofs.parcels.app.differential;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * PostGIS side of the differential test. Every geometry goes into a temporary table whose {@code
 * geom_mm} column has the generation expression of the production {@code parcel.geom_mm} column
 * (read from the migrated schema, ADR-005), so the integer-millimetre checks run on exactly what
 * the service stores. Predicates on the millimetre copy are exact (integers below 2^53).
 */
final class Postgis {

  /** Extent of the fixtures ({@code grid.json} {@code extentMm}, inclusive), SRID 0, mm. */
  private static final String EXTENT_MM =
      "ST_MakeEnvelope(500000000, 500000000, 810000000, 760000000, 0)";

  private final Connection connection;
  private final String mmExpression;
  private int nextKey = 1;

  Postgis(Connection connection) throws SQLException {
    this.connection = connection;
    connection.setAutoCommit(true);
    this.mmExpression =
        string(
            "SELECT generation_expression FROM information_schema.columns"
                + " WHERE table_name = 'parcel' AND column_name = 'geom_mm'");
    try (Statement s = connection.createStatement()) {
      s.execute(
          "CREATE TEMP TABLE probe (k integer PRIMARY KEY, geom geometry,"
              + " geom_mm geometry GENERATED ALWAYS AS ("
              + mmExpression
              + ") STORED)");
    }
  }

  /** The production expression that derives {@code geom_mm} from {@code geom}. */
  String mmExpression() {
    return mmExpression;
  }

  String postgisVersion() throws SQLException {
    return string("SELECT postgis_full_version()");
  }

  String serverVersion() throws SQLException {
    return string("SELECT version()");
  }

  /**
   * Stores a polygon given as WKT in EPSG:3812 metres.
   *
   * @return the probe row, or the PostGIS error if the WKT cannot be constructed
   */
  Stored store(String wktMetres) {
    int key = nextKey++;
    try (PreparedStatement ps =
        connection.prepareStatement(
            "INSERT INTO probe (k, geom) VALUES (?, ST_GeomFromText(?, 3812))")) {
      ps.setInt(1, key);
      ps.setString(2, wktMetres);
      ps.executeUpdate();
      return new Stored(key, null);
    } catch (SQLException e) {
      return new Stored(key, firstLine(e.getMessage()));
    }
  }

  /** A probe row; {@code error} is set when PostGIS could not construct the polygon. */
  record Stored(int key, @Nullable String error) {}

  /**
   * What PostGIS says about one stored polygon.
   *
   * @param error PostGIS error when the polygon could not be constructed (then nothing else is set)
   * @param validMetres {@code ST_IsValid(geom)} (EPSG:3812 metre doubles)
   * @param validMm {@code ST_IsValid(geom_mm)}; a non-empty polygon whose millimetre copy is null
   *     or collapses to empty counts as invalid
   * @param inExtent {@code geom_mm} is covered by the fixtures' extent
   * @param offGridMm largest distance of a scaled metre coordinate from the nearest integer (mm)
   * @param area2Metres {@code ST_Area(geom) * 2e6}: doubled mm², from metre doubles
   * @param area2MmGeos {@code ST_Area(geom_mm) * 2}: doubled mm² by PostGIS's shoelace in doubles
   * @param area2MmExact doubled mm² of the stored {@code geom_mm} vertices, shoelace in {@code
   *     numeric} (exact)
   */
  record Facts(
      @Nullable String error,
      boolean emptyMetres,
      boolean validMetres,
      String reasonMetres,
      boolean validMm,
      String reasonMm,
      boolean inExtent,
      double offGridMm,
      double area2Metres,
      double area2MmGeos,
      @Nullable BigInteger area2MmExact) {

    /** Off the 1 mm grid: a scaled coordinate is more than 0.001 mm from an integer. */
    static final double OFF_GRID_MM = 1e-3;

    boolean constructible() {
      return error == null;
    }

    /** A parcel by PostGIS's account: valid in metres and in mm, non-empty, in extent, on grid. */
    boolean parcelOk() {
      return constructible()
          && !emptyMetres
          && validMetres
          && validMm
          && inExtent
          && offGridMm <= OFF_GRID_MM;
    }

    String summary() {
      if (!constructible()) {
        return "not constructible: " + error;
      }
      return "ST_IsValid metres=%s (%s), mm=%s (%s)%s%s%s"
          .formatted(
              validMetres,
              reasonMetres,
              validMm,
              reasonMm,
              emptyMetres ? ", empty" : "",
              inExtent ? "" : ", outside extent",
              offGridMm > OFF_GRID_MM ? ", off grid by " + offGridMm + " mm" : "");
    }
  }

  Facts facts(Stored stored) throws SQLException {
    if (stored.error() != null) {
      return new Facts(stored.error(), false, false, "", false, "", false, 0, 0, 0, null);
    }
    String sql =
        """
        SELECT ST_IsEmpty(geom), ST_IsValid(geom), ST_IsValidReason(geom),
               geom_mm IS NOT NULL AND ST_IsValid(geom_mm)
                   AND (ST_IsEmpty(geom) OR NOT ST_IsEmpty(geom_mm)),
               CASE WHEN geom_mm IS NULL THEN 'null' ELSE ST_IsValidReason(geom_mm) END
                   || CASE WHEN geom_mm IS NOT NULL AND ST_IsEmpty(geom_mm) THEN ' (empty)'
                           ELSE '' END,
               coalesce(ST_CoveredBy(geom_mm, %s), false),
               (SELECT coalesce(max(greatest(abs(ST_X(d.geom) - round(ST_X(d.geom))),
                                             abs(ST_Y(d.geom) - round(ST_Y(d.geom))))), 0)
                  FROM ST_DumpPoints(ST_Scale(p.geom, 1000, 1000)) d),
               ST_Area(geom) * 2000000,
               coalesce(ST_Area(geom_mm), 0) * 2,
               (SELECT abs(sum(ST_X(a.geom)::numeric * ST_Y(b.geom)::numeric
                               - ST_X(b.geom)::numeric * ST_Y(a.geom)::numeric))
                  FROM ST_DumpPoints(ST_ExteriorRing(p.geom_mm)) a
                  JOIN ST_DumpPoints(ST_ExteriorRing(p.geom_mm)) b
                    ON b.path[1] = a.path[1] + 1)
          FROM probe p WHERE k = ?
        """
            .formatted(EXTENT_MM);
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, stored.key());
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        BigDecimal exact = rs.getBigDecimal(10);
        return new Facts(
            null,
            rs.getBoolean(1),
            rs.getBoolean(2),
            rs.getString(3),
            rs.getBoolean(4),
            rs.getString(5),
            rs.getBoolean(6),
            rs.getDouble(7),
            rs.getDouble(8),
            rs.getDouble(9),
            exact == null ? null : exact.toBigIntegerExact());
      }
    }
  }

  /** Interiors intersect ({@code ST_Relate(a, b, 'T********')}) on the millimetre copies. */
  boolean interiorsIntersectMm(Stored a, Stored b) throws SQLException {
    return relate(a, b, "geom_mm");
  }

  /** The same on the metre doubles (informational: ADR-005 shows why it is not exact). */
  boolean interiorsIntersectMetres(Stored a, Stored b) throws SQLException {
    return relate(a, b, "geom");
  }

  private boolean relate(Stored a, Stored b, String column) throws SQLException {
    return bool(
        "SELECT ST_Relate(a.%1$s, b.%1$s, 'T********') FROM probe a, probe b WHERE a.k = ? AND b.k = ?"
            .formatted(column),
        a.key(),
        b.key());
  }

  /**
   * Union of the pieces against the parent, on the millimetre copies.
   *
   * @param equals {@code ST_Equals(ST_Union(pieces), parent)}
   * @param symDifferenceArea {@code ST_Area(ST_SymDifference(ST_Union(pieces), parent))} in mm²
   */
  record UnionCheck(boolean equals, double symDifferenceArea) {}

  UnionCheck union(List<Stored> pieces, Stored parent) throws SQLException {
    Integer[] keys = pieces.stream().map(Stored::key).toArray(Integer[]::new);
    Array array = connection.createArrayOf("integer", keys);
    try (PreparedStatement ps =
        connection.prepareStatement(
            """
            WITH u AS (SELECT ST_Union(geom_mm) AS g FROM probe WHERE k = ANY (?)),
                 p AS (SELECT geom_mm AS g FROM probe WHERE k = ?)
            SELECT ST_Equals(u.g, p.g), ST_Area(ST_SymDifference(u.g, p.g)) FROM u, p
            """)) {
      ps.setArray(1, array);
      ps.setInt(2, parent.key());
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return new UnionCheck(rs.getBoolean(1), rs.getDouble(2));
      }
    } finally {
      array.free();
    }
  }

  /**
   * Doubled areas (mm²) of {@code ST_Split(parent_mm, blade)}, sorted ascending. The blade is in
   * millimetres; PostGIS does not snap the intersection points to the grid.
   */
  List<Double> splitAreas2(Stored parent, String bladeWktMm) throws SQLException {
    List<Double> out = new ArrayList<>();
    try (PreparedStatement ps =
        connection.prepareStatement(
            """
            SELECT ST_Area(d.geom) * 2 AS a
              FROM probe p, ST_Dump(ST_Split(p.geom_mm, ST_GeomFromText(?, 0))) d
             WHERE p.k = ? ORDER BY a
            """)) {
      ps.setString(1, bladeWktMm);
      ps.setInt(2, parent.key());
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getDouble(1));
        }
      }
    }
    return out;
  }

  /**
   * Evaluates a boolean expression over the stored target ({@code t}, its millimetre copy) and a
   * line ({@code l}, WKT in mm, SRID 0); {@code extent} is the fixtures' extent.
   */
  boolean lineWitness(Stored target, String lineWktMm, String expression) throws SQLException {
    return bool(
        "SELECT "
            + expression
            + " FROM (SELECT geom_mm AS t FROM probe WHERE k = ?) p,"
            + " ST_GeomFromText(?, 0) l, "
            + EXTENT_MM
            + " extent",
        target.key(),
        lineWktMm);
  }

  /**
   * Two lines have the same part inside the target (the same chord, fixtures 0.2.0): equal as point
   * sets, so direction and straight-through points do not matter; a shared stretch is not.
   */
  boolean sameChord(Stored target, String lineA, String lineB) throws SQLException {
    return bool(
        """
        SELECT ST_Equals(ST_Intersection(a, t), ST_Intersection(b, t))
          FROM (SELECT geom_mm AS t FROM probe WHERE k = ?) p,
               ST_GeomFromText(?, 0) a, ST_GeomFromText(?, 0) b
        """,
        target.key(),
        lineA,
        lineB);
  }

  private boolean bool(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getBoolean(1);
      }
    }
  }

  private String string(String sql) throws SQLException {
    try (Statement s = connection.createStatement();
        ResultSet rs = s.executeQuery(sql)) {
      if (!rs.next()) {
        throw new IllegalStateException("no row for " + sql);
      }
      String value = rs.getString(1);
      if (value == null) {
        throw new IllegalStateException("null for " + sql);
      }
      return value;
    }
  }

  private static String firstLine(@Nullable String message) {
    if (message == null) {
      return "error";
    }
    int nl = message.indexOf('\n');
    return nl < 0 ? message : message.substring(0, nl);
  }
}
