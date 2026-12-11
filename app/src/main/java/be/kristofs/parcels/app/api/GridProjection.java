package be.kristofs.parcels.app.api;

import java.math.BigDecimal;
import java.math.RoundingMode;
import org.jspecify.annotations.Nullable;
import org.locationtech.proj4j.CRSFactory;
import org.locationtech.proj4j.CoordinateReferenceSystem;
import org.locationtech.proj4j.CoordinateTransform;
import org.locationtech.proj4j.CoordinateTransformFactory;
import org.locationtech.proj4j.ProjCoordinate;

/**
 * WGS84 to and from the canonical grid with Proj4J, the rules of the shared fixtures ({@code
 * grid.json} {@code wgs84}):
 *
 * <ul>
 *   <li>{@link #toGridMm}: project, metres × 1000, round half toward +infinity ({@code
 *       Math.round}).
 *   <li>{@link #fromGrid}: inverse projection, degrees rounded to 9 decimals half up on the binary
 *       value ({@code new BigDecimal(double).setScale(9, HALF_UP)}).
 * </ul>
 *
 * <p>The projection string is {@code grid.json} {@code proj4WithoutTypeCrs}: the {@code +type=crs}
 * marker is not a projection parameter, and older Proj4J versions reject it. WGS84 is {@code
 * EPSG:4326} from proj4j-epsg; its datum and the grid's GRS80 with zero {@code +towgs84} are
 * treated as equal, so no datum shift is applied (as in proj4 for JavaScript). Results for all
 * {@code roundtrip.json} cases: ADR-010.
 *
 * <p>Proj4J transforms keep scratch state, so each thread gets its own pair.
 */
final class GridProjection {

  /** {@code grid.json} {@code proj4WithoutTypeCrs} (fixtures 0.1.2). */
  static final String PROJ4 =
      "+proj=lcc +lat_0=50.797815 +lon_0=4.35921583333333 +lat_1=49.8333333333333"
          + " +lat_2=51.1666666666667 +x_0=649328 +y_0=665262 +ellps=GRS80"
          + " +towgs84=0,0,0,0,0,0,0 +units=m +no_defs";

  /** {@code grid.json} {@code wgs84.decimals}. */
  static final int DECIMALS = 9;

  private static final ThreadLocal<CoordinateTransform[]> TRANSFORMS =
      ThreadLocal.withInitial(GridProjection::createTransforms);

  private GridProjection() {}

  private static CoordinateTransform[] createTransforms() {
    CRSFactory crs = new CRSFactory();
    CoordinateReferenceSystem grid = crs.createFromParameters("EPSG:3812", PROJ4);
    CoordinateReferenceSystem wgs84 = crs.createFromName("EPSG:4326");
    CoordinateTransformFactory factory = new CoordinateTransformFactory();
    return new CoordinateTransform[] {
      factory.createTransform(wgs84, grid), factory.createTransform(grid, wgs84)
    };
  }

  /**
   * The grid point of a WGS84 position, in integer millimetres {@code [x, y]}, or null when the
   * position cannot be projected (e.g. a latitude beyond the pole).
   */
  static long @Nullable [] toGridMm(double lon, double lat) {
    if (!Double.isFinite(lon) || !Double.isFinite(lat)) {
      return null;
    }
    ProjCoordinate out = new ProjCoordinate();
    try {
      TRANSFORMS.get()[0].transform(new ProjCoordinate(lon, lat), out);
    } catch (RuntimeException e) {
      return null;
    }
    if (!Double.isFinite(out.x) || !Double.isFinite(out.y)) {
      return null;
    }
    return new long[] {Math.round(out.x * 1000), Math.round(out.y * 1000)};
  }

  /**
   * The WGS84 position {@code [lon, lat]} of a point in EPSG:3812 metres, 9 decimals, or null when
   * it cannot be projected.
   */
  static BigDecimal @Nullable [] fromGrid(double x, double y) {
    ProjCoordinate out = new ProjCoordinate();
    try {
      TRANSFORMS.get()[1].transform(new ProjCoordinate(x, y), out);
    } catch (RuntimeException e) {
      return null;
    }
    if (!Double.isFinite(out.x) || !Double.isFinite(out.y)) {
      return null;
    }
    return new BigDecimal[] {degrees(out.x), degrees(out.y)};
  }

  private static BigDecimal degrees(double value) {
    return new BigDecimal(value).setScale(DECIMALS, RoundingMode.HALF_UP);
  }
}
