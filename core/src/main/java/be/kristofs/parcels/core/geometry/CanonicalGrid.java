package be.kristofs.parcels.core.geometry;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.PrecisionModel;

/**
 * The canonical grid: Belgian Lambert 2008 (EPSG:3812) in metres, snapped to whole millimetres.
 * Coordinates stay in metres so that SRID 3812 and planar area mean what PostGIS expects.
 */
public final class CanonicalGrid {

  /** Belgian Lambert 2008. */
  public static final int SRID = 3812;

  /** Grid points per metre: 1 mm. */
  public static final double SCALE = 1000;

  /** Fixed 1 mm precision. */
  public static final PrecisionModel PRECISION = new PrecisionModel(SCALE);

  /** Creates geometries with SRID 3812 on the 1 mm grid. */
  public static final GeometryFactory FACTORY = new GeometryFactory(PRECISION, SRID);

  private CanonicalGrid() {}

  /** True when every coordinate is already a grid point (snapping changes nothing). */
  public static boolean isOnGrid(Geometry geometry) {
    for (Coordinate c : geometry.getCoordinates()) {
      if (PRECISION.makePrecise(c.x) != c.x || PRECISION.makePrecise(c.y) != c.y) {
        return false;
      }
    }
    return true;
  }
}
