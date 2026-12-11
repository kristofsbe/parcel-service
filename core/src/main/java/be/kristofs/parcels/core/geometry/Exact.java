package be.kristofs.parcels.core.geometry;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Exact predicates on integer millimetres.
 *
 * <p>Overflow: positions are inside the extent (at most 8.1e8 mm, differences at most 3.1e8 mm). A
 * cross product of differences is at most 2 * (3.1e8)^2 < 2e17, and in doubled coordinates (used
 * for midpoints) below 8e17, so {@code long} (9.2e18) holds them. The arithmetic still uses {@code
 * Math.*Exact} so a violated bound throws instead of returning a wrong answer. Rational points
 * (computed intersections) use {@link BigInteger}.
 */
final class Exact {

  private Exact() {}

  /** Twice the signed area of triangle (o, a, b); positive when counter-clockwise. */
  static long cross(GridPoint o, GridPoint a, GridPoint b) {
    return cross(a.x() - o.x(), a.y() - o.y(), b.x() - o.x(), b.y() - o.y());
  }

  static long cross(long ax, long ay, long bx, long by) {
    return Math.subtractExact(Math.multiplyExact(ax, by), Math.multiplyExact(ay, bx));
  }

  static long dot(long ax, long ay, long bx, long by) {
    return Math.addExact(Math.multiplyExact(ax, bx), Math.multiplyExact(ay, by));
  }

  static int orient(GridPoint o, GridPoint a, GridPoint b) {
    return Long.signum(cross(o, a, b));
  }

  /** p is collinear with a-b and inside its bounding box (so on the closed segment). */
  static boolean onClosedSegment(GridPoint p, GridPoint a, GridPoint b) {
    return orient(a, b, p) == 0 && inBox(p, a, b);
  }

  /** p is on the segment a-b and differs from both endpoints. */
  static boolean strictlyInsideSegment(GridPoint p, GridPoint a, GridPoint b) {
    return !p.equals(a) && !p.equals(b) && onClosedSegment(p, a, b);
  }

  private static boolean inBox(GridPoint p, GridPoint a, GridPoint b) {
    return Math.min(a.x(), b.x()) <= p.x()
        && p.x() <= Math.max(a.x(), b.x())
        && Math.min(a.y(), b.y()) <= p.y()
        && p.y() <= Math.max(a.y(), b.y());
  }

  static boolean boxesOverlap(GridPoint a, GridPoint b, GridPoint c, GridPoint d) {
    return Math.max(a.x(), b.x()) >= Math.min(c.x(), d.x())
        && Math.max(c.x(), d.x()) >= Math.min(a.x(), b.x())
        && Math.max(a.y(), b.y()) >= Math.min(c.y(), d.y())
        && Math.max(c.y(), d.y()) >= Math.min(a.y(), b.y());
  }

  /** Closed segments a-b and c-d share at least one point. */
  static boolean segmentsIntersect(GridPoint a, GridPoint b, GridPoint c, GridPoint d) {
    if (!boxesOverlap(a, b, c, d)) {
      return false;
    }
    int o1 = orient(a, b, c);
    int o2 = orient(a, b, d);
    int o3 = orient(c, d, a);
    int o4 = orient(c, d, b);
    if ((o1 == 0 && inBox(c, a, b))
        || (o2 == 0 && inBox(d, a, b))
        || (o3 == 0 && inBox(a, c, d))
        || (o4 == 0 && inBox(b, c, d))) {
      return true;
    }
    return o1 * o2 < 0 && o3 * o4 < 0;
  }

  /** Collinear segments a-b and c-d overlap over a positive length. */
  static boolean collinearOverlap(GridPoint a, GridPoint b, GridPoint c, GridPoint d) {
    if (orient(a, b, c) != 0 || orient(a, b, d) != 0) {
      return false;
    }
    long dx = b.x() - a.x();
    long dy = b.y() - a.y();
    long len = dot(dx, dy, dx, dy);
    long tc = dot(c.x() - a.x(), c.y() - a.y(), dx, dy);
    long td = dot(d.x() - a.x(), d.y() - a.y(), dx, dy);
    long lo = Math.max(0, Math.min(tc, td));
    long hi = Math.min(len, Math.max(tc, td));
    return lo < hi;
  }

  /** floor(num / den + 1/2) for den > 0: the canonical rounding rule, exact. */
  static long roundHalfUp(BigInteger num, BigInteger den) {
    BigInteger[] qr = num.shiftLeft(1).add(den).divideAndRemainder(den.shiftLeft(1));
    BigInteger q = qr[0];
    if (qr[1].signum() < 0) {
      q = q.subtract(BigInteger.ONE);
    }
    return q.longValueExact();
  }

  /**
   * Twice the signed area of a ring (open: last position not repeated), shoelace relative to the
   * first position. Positive when counter-clockwise. Falls back to {@link BigInteger} if a partial
   * sum would overflow.
   */
  static long twiceSignedArea(List<GridPoint> ring) {
    int n = ring.size();
    if (n < 3) {
      return 0;
    }
    GridPoint o = ring.get(0);
    try {
      long sum = 0;
      for (int i = 1; i < n - 1; i++) {
        sum = Math.addExact(sum, cross(o, ring.get(i), ring.get(i + 1)));
      }
      return sum;
    } catch (ArithmeticException overflow) {
      BigInteger sum = BigInteger.ZERO;
      for (int i = 1; i < n - 1; i++) {
        GridPoint a = ring.get(i);
        GridPoint b = ring.get(i + 1);
        BigInteger ax = BigInteger.valueOf(a.x() - o.x());
        BigInteger ay = BigInteger.valueOf(a.y() - o.y());
        BigInteger bx = BigInteger.valueOf(b.x() - o.x());
        BigInteger by = BigInteger.valueOf(b.y() - o.y());
        sum = sum.add(ax.multiply(by).subtract(ay.multiply(bx)));
      }
      return sum.longValueExact();
    }
  }

  // ---- validity (grid.json validity, in checkOrder after the coordinate checks) ------------

  /** A vertex visited twice (the ring has no consecutive repeats), or null. */
  static @Nullable GridPoint firstDuplicate(List<GridPoint> ring) {
    Set<GridPoint> seen = new HashSet<>();
    for (GridPoint p : ring) {
      if (!seen.add(p)) {
        return p;
      }
    }
    return null;
  }

  /** All vertices on one line (at least 3 distinct vertices, no consecutive repeats). */
  static boolean allCollinear(List<GridPoint> ring) {
    GridPoint a = ring.get(0);
    GridPoint b = ring.get(1);
    for (int i = 2; i < ring.size(); i++) {
      if (orient(a, b, ring.get(i)) != 0) {
        return false;
      }
    }
    return true;
  }

  /**
   * First place where a closed ring (open list, no repeats) is not simple, or null: two adjacent
   * edges fold back over each other, or two non-adjacent edges share any point.
   */
  static @Nullable GridPoint firstSelfIntersection(List<GridPoint> ring) {
    int n = ring.size();
    for (int i = 0; i < n; i++) {
      GridPoint a = ring.get(i);
      GridPoint b = ring.get((i + 1) % n);
      GridPoint c = ring.get((i + 2) % n);
      if (orient(a, b, c) == 0
          && dot(a.x() - b.x(), a.y() - b.y(), c.x() - b.x(), c.y() - b.y()) > 0) {
        return b;
      }
    }
    for (int i = 0; i < n; i++) {
      GridPoint a = ring.get(i);
      GridPoint b = ring.get((i + 1) % n);
      for (int j = i + 2; j < n; j++) {
        if (i == 0 && j == n - 1) {
          continue; // adjacent through the closing vertex
        }
        GridPoint c = ring.get(j);
        GridPoint d = ring.get((j + 1) % n);
        if (segmentsIntersect(a, b, c, d)) {
          return representative(a, b, c, d);
        }
      }
    }
    return null;
  }

  private static GridPoint representative(GridPoint a, GridPoint b, GridPoint c, GridPoint d) {
    for (GridPoint p : List.of(c, d)) {
      if (onClosedSegment(p, a, b)) {
        return p;
      }
    }
    for (GridPoint p : List.of(a, b)) {
      if (onClosedSegment(p, c, d)) {
        return p;
      }
    }
    return a;
  }

  // ---- rings -------------------------------------------------------------------------------

  /** Removes consecutive duplicates, treating the list as a closed ring. */
  static List<GridPoint> withoutConsecutiveDuplicatesRing(List<GridPoint> points) {
    List<GridPoint> out = new ArrayList<>(points.size());
    for (GridPoint p : points) {
      if (out.isEmpty() || !out.get(out.size() - 1).equals(p)) {
        out.add(p);
      }
    }
    while (out.size() > 1 && out.get(0).equals(out.get(out.size() - 1))) {
      out.remove(out.size() - 1);
    }
    return out;
  }

  /** Rotation of an open ring that starts at its lexicographically smallest vertex. */
  static List<GridPoint> rotateToSmallest(List<GridPoint> ring) {
    int best = 0;
    for (int i = 1; i < ring.size(); i++) {
      if (GridPoint.LEXICOGRAPHIC.compare(ring.get(i), ring.get(best)) < 0) {
        best = i;
      }
    }
    List<GridPoint> out = new ArrayList<>(ring.size());
    for (int i = 0; i < ring.size(); i++) {
      out.add(ring.get((best + i) % ring.size()));
    }
    return out;
  }

  /** Orders canonical rings vertex by vertex (lexicographic), then by length. */
  static int compareRings(List<GridPoint> a, List<GridPoint> b) {
    int n = Math.min(a.size(), b.size());
    for (int i = 0; i < n; i++) {
      int c = GridPoint.LEXICOGRAPHIC.compare(a.get(i), b.get(i));
      if (c != 0) {
        return c;
      }
    }
    return Integer.compare(a.size(), b.size());
  }

  /** p lies on one of the ring's edges. */
  static boolean onRing(GridPoint p, List<GridPoint> ring) {
    int n = ring.size();
    for (int i = 0; i < n; i++) {
      if (onClosedSegment(p, ring.get(i), ring.get((i + 1) % n))) {
        return true;
      }
    }
    return false;
  }

  /** p lies strictly inside the ring (not on it). */
  static boolean strictlyInside(GridPoint p, List<GridPoint> ring) {
    return !onRing(p, ring) && insideByCrossing(RationalPoint.of(p), ring);
  }

  /**
   * Crossing-number test for a rational point that is not on the ring. Exact: compares {@code a.y *
   * d} with {@code y} and takes the sign of the cross product scaled by d (d > 0).
   */
  static boolean insideByCrossing(RationalPoint p, List<GridPoint> ring) {
    boolean inside = false;
    int n = ring.size();
    BigInteger d = p.d();
    for (int i = 0; i < n; i++) {
      GridPoint a = ring.get(i);
      GridPoint b = ring.get((i + 1) % n);
      BigInteger ay = BigInteger.valueOf(a.y()).multiply(d);
      BigInteger by = BigInteger.valueOf(b.y()).multiply(d);
      if ((ay.compareTo(p.y()) > 0) != (by.compareTo(p.y()) > 0)) {
        BigInteger ax = BigInteger.valueOf(a.x()).multiply(d);
        BigInteger ex = BigInteger.valueOf(b.x() - a.x());
        BigInteger ey = BigInteger.valueOf(b.y() - a.y());
        int c = ex.multiply(p.y().subtract(ay)).subtract(ey.multiply(p.x().subtract(ax))).signum();
        if (b.y() > a.y() ? c > 0 : c < 0) {
          inside = !inside;
        }
      }
    }
    return inside;
  }
}
