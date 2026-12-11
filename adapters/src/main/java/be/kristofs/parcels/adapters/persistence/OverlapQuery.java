package be.kristofs.parcels.adapters.persistence;

import be.kristofs.parcels.core.geometry.CanonicalGrid;
import java.sql.Array;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.io.ParseException;
import org.locationtech.jts.io.WKBReader;
import org.locationtech.jts.io.WKBWriter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Finds active parcels in a dataset whose interiors intersect a candidate shape: {@code
 * ST_Intersects AND NOT ST_Touches}, so containment and equality count and shared edges do not.
 * Only meaningful under the dataset lock; it runs in the caller's transaction.
 */
@Component
public class OverlapQuery {

  /** Overlap geometries are display output; their vertices may fall between grid points. */
  private static final GeometryFactory OVERLAP_FACTORY =
      new GeometryFactory(new PrecisionModel(), CanonicalGrid.SRID);

  /**
   * Runs on the integer-millimetre copy ({@code geom_mm}, see V2): exact predicates, so a vertex
   * lying on a neighbour's slanted edge (a legal T-junction) is not a sliver overlap. The overlap
   * is computed in millimetres too and scaled back to metres; its area is in m².
   */
  private static final String SQL =
      """
      SELECT p.id,
             ST_AsBinary(ST_Scale(x.overlap_mm, 0.001, 0.001)) AS overlap,
             ST_Area(x.overlap_mm) / 1e6 AS overlap_area
        FROM parcel p
       CROSS JOIN (SELECT ST_SnapToGrid(ST_Scale(ST_GeomFromWKB(?, 0), 1000, 1000), 1) AS geom_mm) c
       CROSS JOIN LATERAL
             (SELECT ST_CollectionExtract(ST_Intersection(p.geom_mm, c.geom_mm), 3) AS overlap_mm) x
       WHERE p.dataset_id = ?
         AND p.status = 'active'
         AND p.id <> ALL (?)
         AND p.geom_mm && c.geom_mm
         AND ST_Intersects(p.geom_mm, c.geom_mm)
         AND NOT ST_Touches(p.geom_mm, c.geom_mm)
       ORDER BY p.id
      """;

  private final JdbcTemplate jdbc;

  public OverlapQuery(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Conflicts of {@code candidate} with the active parcels of the dataset, ordered by parcel id.
   *
   * @param candidate a polygon in EPSG:3812, already validated and on the grid
   * @param excludeIds parcels to ignore, e.g. the parcel being replaced
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public List<OverlapConflict> conflicts(
      UUID datasetId, Polygon candidate, Collection<UUID> excludeIds) {
    if (candidate.getSRID() != CanonicalGrid.SRID) {
      throw new IllegalArgumentException(
          "candidate must have SRID " + CanonicalGrid.SRID + ", not " + candidate.getSRID());
    }
    byte[] wkb = new WKBWriter().write(candidate);
    return jdbc.query(
        SQL,
        ps -> {
          Array exclude = ps.getConnection().createArrayOf("uuid", excludeIds.toArray());
          ps.setBytes(1, wkb);
          ps.setObject(2, datasetId);
          ps.setArray(3, exclude);
        },
        (rs, row) ->
            new OverlapConflict(
                rs.getObject("id", UUID.class),
                readWkb(rs.getBytes("overlap")),
                rs.getDouble("overlap_area")));
  }

  private static Geometry readWkb(byte[] wkb) {
    try {
      return new WKBReader(OVERLAP_FACTORY).read(wkb);
    } catch (ParseException e) {
      throw new IllegalStateException("PostGIS returned unreadable WKB", e);
    }
  }
}
