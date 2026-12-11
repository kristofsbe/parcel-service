package be.kristofs.parcels.adapters.persistence;

import be.kristofs.parcels.core.geometry.CanonicalGrid;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Polygon;

/** Test shapes near the Lambert 2008 origin, given as offsets in metres. */
final class Shapes {

  static final double X0 = 650000;
  static final double Y0 = 670000;

  private Shapes() {}

  /** Axis-aligned rectangle from (x1, y1) to (x2, y2), offsets from the origin. */
  static Polygon rect(double x1, double y1, double x2, double y2) {
    return polygon(x1, y1, x2, y1, x2, y2, x1, y2);
  }

  /** Closed polygon through the given offset pairs (the first point is repeated at the end). */
  static Polygon polygon(double... xy) {
    Coordinate[] ring = new Coordinate[xy.length / 2 + 1];
    for (int i = 0; i < xy.length / 2; i++) {
      ring[i] = new Coordinate(grid(X0 + xy[2 * i]), grid(Y0 + xy[2 * i + 1]));
    }
    ring[ring.length - 1] = ring[0].copy();
    return CanonicalGrid.FACTORY.createPolygon(ring);
  }

  /** The double nearest to the millimetre value, as PostGIS parses it from text. */
  static double grid(double metres) {
    return Math.round(metres * 1000) / 1000.0;
  }

  /**
   * A legal T-junction on the slanted edge (0,0)-(3,7): {@code [plain, tee]} where {@code tee} has
   * an extra vertex at the k-th integer-millimetre point of that edge (0.003k, 0.007k) and lies to
   * its right, {@code plain} lies to its left without that vertex. If {@code teeOnLeft}, the extra
   * vertex goes on the left shape instead.
   */
  static Polygon[] tJunction(int k, boolean teeOnLeft) {
    double vx = 0.003 * k;
    double vy = 0.007 * k;
    Polygon left =
        teeOnLeft ? polygon(0, 0, vx, vy, 3, 7, -5, 7, -5, 0) : polygon(0, 0, 3, 7, -5, 7, -5, 0);
    Polygon right =
        teeOnLeft ? polygon(0, 0, 10, 0, 10, 7, 3, 7) : polygon(0, 0, 10, 0, 10, 7, 3, 7, vx, vy);
    return new Polygon[] {left, right};
  }
}
