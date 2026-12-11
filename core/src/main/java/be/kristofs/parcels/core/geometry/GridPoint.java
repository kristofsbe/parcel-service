package be.kristofs.parcels.core.geometry;

import java.util.Comparator;
import org.locationtech.jts.geom.Coordinate;

/** A grid point in integer millimetres (EPSG:3812). Internal: all exact arithmetic uses these. */
record GridPoint(long x, long y) {

  /**
   * Lexicographic order (smallest x, then smallest y): the order of canonical ring starts, of
   * pieces and of inserted points ({@code grid.json} {@code ring.start}).
   */
  static final Comparator<GridPoint> LEXICOGRAPHIC =
      Comparator.comparingLong(GridPoint::x).thenComparingLong(GridPoint::y);

  /** Snaps a position in metres to the nearest grid point (half toward positive infinity). */
  static GridPoint snap(Coordinate c) {
    return new GridPoint(
        Math.round(c.x * CanonicalGrid.SCALE), Math.round(c.y * CanonicalGrid.SCALE));
  }

  /**
   * Converts a position that is already a grid point inside the extent.
   *
   * @throws IllegalArgumentException when the position is off the grid or out of the extent
   */
  static GridPoint ofOnGrid(Coordinate c) {
    if (!CanonicalGrid.isGridPoint(c) || !CanonicalGrid.inExtent(c)) {
      throw new IllegalArgumentException("not a grid point inside the extent: " + c);
    }
    return snap(c);
  }

  boolean inExtent() {
    return x >= CanonicalGrid.MIN_X_MM
        && x <= CanonicalGrid.MAX_X_MM
        && y >= CanonicalGrid.MIN_Y_MM
        && y <= CanonicalGrid.MAX_Y_MM;
  }

  double xMetres() {
    return x / CanonicalGrid.SCALE;
  }

  double yMetres() {
    return y / CanonicalGrid.SCALE;
  }

  Coordinate toCoordinate() {
    return new Coordinate(xMetres(), yMetres());
  }
}
