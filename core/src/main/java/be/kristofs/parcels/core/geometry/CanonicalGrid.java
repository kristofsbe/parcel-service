package be.kristofs.parcels.core.geometry;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.CoordinateSequence;
import org.locationtech.jts.geom.CoordinateSequenceFilter;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.PrecisionModel;

/**
 * The canonical grid: Belgian Lambert 2008 (EPSG:3812) in metres, snapped to whole millimetres.
 * Coordinates stay in metres so that SRID 3812 and planar area mean what PostGIS expects.
 *
 * <p>The factory does not snap by itself: a {@link PrecisionModel} on a factory only describes the
 * grid. Input is snapped explicitly with {@link #snap(Geometry)}; the validator refuses positions
 * that are not grid points ({@code non-integer-coordinate}) instead of snapping silently.
 *
 * <p>Rounding rule (parcel-editor fixtures v0.1.2, {@code grid.json} {@code snapping}): per axis
 * floor(v + 1/2), half a millimetre toward positive infinity. For input in metres that is {@code
 * Math.round(x * 1000) / 1000}, what JTS {@code PrecisionModel.makePrecise} does for this scale;
 * computed points (cut intersections) are rounded from their exact rational value instead.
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

  /**
   * Accepted extent in integer millimetres, inclusive ({@code grid.json} {@code extentMm}): Belgium
   * with a margin. Positions outside are {@code out-of-extent}. The bound also keeps every exact
   * integer product in this package inside {@code long}.
   */
  public static final long MIN_X_MM = 500_000_000L;

  /** Upper x bound in mm, inclusive. */
  public static final long MAX_X_MM = 810_000_000L;

  /** Lower y bound in mm, inclusive. */
  public static final long MIN_Y_MM = 500_000_000L;

  /** Upper y bound in mm, inclusive. */
  public static final long MAX_Y_MM = 760_000_000L;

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

  /** True when the position is finite and inside the accepted extent (on or off the grid). */
  public static boolean inExtent(Coordinate c) {
    return Double.isFinite(c.x)
        && Double.isFinite(c.y)
        && c.x * SCALE >= MIN_X_MM
        && c.x * SCALE <= MAX_X_MM
        && c.y * SCALE >= MIN_Y_MM
        && c.y * SCALE <= MAX_Y_MM;
  }

  /** True when both values are whole millimetres. */
  public static boolean isGridPoint(Coordinate c) {
    return Double.isFinite(c.x)
        && Double.isFinite(c.y)
        && PRECISION.makePrecise(c.x) == c.x
        && PRECISION.makePrecise(c.y) == c.y;
  }

  /** Snaps one value in metres to the grid. */
  public static double snap(double metres) {
    return PRECISION.makePrecise(metres);
  }

  /**
   * Returns a copy of the geometry with every coordinate snapped to the grid, built by {@link
   * #FACTORY} (SRID 3812, fixed precision). Only coordinates move: repeated positions or collapsed
   * rings that snapping creates are left for the validator to report.
   */
  public static Geometry snap(Geometry geometry) {
    Geometry copy = FACTORY.createGeometry(geometry);
    copy.apply(SnapFilter.INSTANCE);
    copy.geometryChanged();
    return copy;
  }

  private enum SnapFilter implements CoordinateSequenceFilter {
    INSTANCE;

    @Override
    public void filter(CoordinateSequence seq, int i) {
      seq.setOrdinate(i, CoordinateSequence.X, snap(seq.getX(i)));
      seq.setOrdinate(i, CoordinateSequence.Y, snap(seq.getY(i)));
    }

    @Override
    public boolean isDone() {
      return false;
    }

    @Override
    public boolean isGeometryChanged() {
      return true;
    }
  }
}
