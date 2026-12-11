package be.kristofs.parcels.core.geometry;

import java.math.BigInteger;
import org.jspecify.annotations.Nullable;

/**
 * An exact point (x / d, y / d) in millimetres with d > 0, reduced, so equal points are equal
 * records. Internal: exact cut intersections before they are snapped.
 */
record RationalPoint(BigInteger x, BigInteger y, BigInteger d) {

  RationalPoint {
    if (d.signum() <= 0) {
      throw new ArithmeticException("denominator must be positive");
    }
    BigInteger g = x.gcd(y).gcd(d);
    if (!g.equals(BigInteger.ONE)) {
      x = x.divide(g);
      y = y.divide(g);
      d = d.divide(g);
    }
  }

  static RationalPoint of(GridPoint p) {
    return new RationalPoint(BigInteger.valueOf(p.x()), BigInteger.valueOf(p.y()), BigInteger.ONE);
  }

  /** a + t * (b - a). */
  static RationalPoint along(GridPoint a, GridPoint b, Rational t) {
    BigInteger x =
        BigInteger.valueOf(a.x())
            .multiply(t.d())
            .add(BigInteger.valueOf(b.x() - a.x()).multiply(t.n()));
    BigInteger y =
        BigInteger.valueOf(a.y())
            .multiply(t.d())
            .add(BigInteger.valueOf(b.y() - a.y()).multiply(t.n()));
    return new RationalPoint(x, y, t.d());
  }

  /** Snapped with the canonical rule: per axis floor(v + 1/2). */
  GridPoint snapped() {
    return new GridPoint(Exact.roundHalfUp(x, d), Exact.roundHalfUp(y, d));
  }

  /** The point itself when it is a grid point, else null. */
  @Nullable GridPoint asGridPoint() {
    return d.equals(BigInteger.ONE) ? new GridPoint(x.longValueExact(), y.longValueExact()) : null;
  }

  /** Parameter of this point along a-b (the point must lie on the line a-b). */
  Rational parameterOn(GridPoint a, GridPoint b) {
    BigInteger ex = BigInteger.valueOf(b.x() - a.x());
    BigInteger ey = BigInteger.valueOf(b.y() - a.y());
    BigInteger px = x.subtract(BigInteger.valueOf(a.x()).multiply(d));
    BigInteger py = y.subtract(BigInteger.valueOf(a.y()).multiply(d));
    return new Rational(
        px.multiply(ex).add(py.multiply(ey)), d.multiply(ex.multiply(ex).add(ey.multiply(ey))));
  }

  /** Exactly on the closed segment a-b. */
  boolean onSegment(GridPoint a, GridPoint b) {
    BigInteger ex = BigInteger.valueOf(b.x() - a.x());
    BigInteger ey = BigInteger.valueOf(b.y() - a.y());
    BigInteger px = x.subtract(BigInteger.valueOf(a.x()).multiply(d));
    BigInteger py = y.subtract(BigInteger.valueOf(a.y()).multiply(d));
    if (ex.multiply(py).subtract(ey.multiply(px)).signum() != 0) {
      return false;
    }
    Rational t = parameterOn(a, b);
    return t.compareTo(Rational.ZERO) >= 0 && t.compareTo(Rational.ONE) <= 0;
  }

  /** Exactly on the segment a-b and not at either endpoint. */
  boolean strictlyInside(GridPoint a, GridPoint b) {
    GridPoint g = asGridPoint();
    if (g != null && (g.equals(a) || g.equals(b))) {
      return false;
    }
    return onSegment(a, b);
  }
}
