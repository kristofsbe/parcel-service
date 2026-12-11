package be.kristofs.parcels.core.geometry;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.Polygon;

/**
 * Exact planar area on the grid: shoelace on integer millimetres, as twice the area in mm² (always
 * an integer). Area in m² is that value divided by 2,000,000.
 */
public final class Area {

  /** Twice-area units (mm²) per m². */
  public static final double TWICE_MM2_PER_M2 = 2_000_000.0;

  private Area() {}

  /**
   * Twice the area of an on-grid polygon in mm², exact: the shell minus its holes.
   *
   * @throws IllegalArgumentException when a position is off the grid or out of range
   */
  public static long twiceAreaMm2(Polygon polygon) {
    if (polygon.isEmpty()) {
      return 0;
    }
    long area = Math.abs(Exact.twiceSignedArea(openRing(polygon.getExteriorRing())));
    for (int i = 0; i < polygon.getNumInteriorRing(); i++) {
      area =
          Math.subtractExact(
              area, Math.abs(Exact.twiceSignedArea(openRing(polygon.getInteriorRingN(i)))));
    }
    return area;
  }

  /** Twice the area in mm² of the polygonal parts of a geometry (Polygon or MultiPolygon). */
  public static long twiceAreaMm2(Geometry polygonal) {
    long sum = 0;
    for (int i = 0; i < polygonal.getNumGeometries(); i++) {
      if (polygonal.getGeometryN(i) instanceof Polygon p) {
        sum = Math.addExact(sum, twiceAreaMm2(p));
      }
    }
    return sum;
  }

  /** Planar area of an on-grid polygon in m². */
  public static double areaM2(Polygon polygon) {
    return toM2(twiceAreaMm2(polygon));
  }

  /** Converts twice-area in mm² to m². */
  public static double toM2(long twiceAreaMm2) {
    return twiceAreaMm2 / TWICE_MM2_PER_M2;
  }

  /** Twice-area in mm² as an exact decimal string in m² (at most 7 decimals). */
  public static String formatM2(long twiceAreaMm2) {
    return new BigDecimal(twiceAreaMm2)
        .divide(BigDecimal.valueOf(2_000_000))
        .stripTrailingZeros()
        .toPlainString();
  }

  static List<GridPoint> openRing(LinearRing ring) {
    Coordinate[] coordinates = ring.getCoordinates();
    List<GridPoint> out = new ArrayList<>(coordinates.length);
    for (int i = 0; i + 1 < coordinates.length; i++) {
      out.add(GridPoint.ofOnGrid(coordinates[i]));
    }
    return out;
  }
}
