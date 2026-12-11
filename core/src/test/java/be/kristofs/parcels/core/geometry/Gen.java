package be.kristofs.parcels.core.geometry;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import org.locationtech.jts.algorithm.ConvexHull;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;

/**
 * Seeded generators for the property tests: on-grid simple polygons in EPSG:3812 (convex, star,
 * L-shapes, near-degenerate thin ones, rectilinear) and cut lines (through the interior, through
 * vertices, along edges, between boundary points, bent, crossing each other).
 */
final class Gen {

  enum Shape {
    CONVEX,
    STAR,
    L_AXIS,
    L_ROTATED,
    THIN,
    RECTANGLE
  }

  final SplittableRandom r;

  Gen(SplittableRandom r) {
    this.r = r;
  }

  // ---- numbers ------------------------------------------------------------------------------

  long between(long lo, long hiInclusive) {
    return lo + r.nextLong(hiInclusive - lo + 1);
  }

  int between(int lo, int hiInclusive) {
    return lo + r.nextInt(hiInclusive - lo + 1);
  }

  /** A centre well inside the accepted extent, in mm. */
  GridPoint centre() {
    return new GridPoint(between(600_000_000L, 700_000_000L), between(600_000_000L, 700_000_000L));
  }

  // ---- polygons -----------------------------------------------------------------------------

  Shape shape() {
    Shape[] all = Shape.values();
    return all[r.nextInt(all.length)];
  }

  /** A polygon of the given shape on the grid (not necessarily valid). */
  Polygon polygon(Shape shape) {
    return switch (shape) {
      case CONVEX -> convex();
      case STAR -> star();
      case L_AXIS -> lShape(false);
      case L_ROTATED -> lShape(true);
      case THIN -> thin();
      case RECTANGLE -> rectangle();
    };
  }

  Polygon polygon() {
    return polygon(shape());
  }

  /** A valid polygon under the rules, of a random shape. */
  ValidPolygon validPolygon(GeometryRules rules) {
    return validPolygon(rules, shape());
  }

  ValidPolygon validPolygon(GeometryRules rules, Shape shape) {
    for (int attempt = 0; attempt < 1_000; attempt++) {
      if (PolygonValidator.validate(polygon(shape), rules) instanceof Validation.Valid v) {
        return v.polygon();
      }
    }
    throw new IllegalStateException("no valid " + shape + " polygon in 1000 attempts");
  }

  /** A valid rectilinear polygon (axis-aligned rectangle or L). */
  ValidPolygon validRectilinear(GeometryRules rules) {
    return validPolygon(rules, r.nextBoolean() ? Shape.RECTANGLE : Shape.L_AXIS);
  }

  Polygon convex() {
    GridPoint c = centre();
    double radius = between(2_000, 300_000);
    int k = between(3, 12);
    List<Coordinate> points = new ArrayList<>();
    for (int i = 0; i < k; i++) {
      double a = r.nextDouble() * 2 * Math.PI;
      points.add(
          mm(c.x() + Math.round(radius * Math.cos(a)), c.y() + Math.round(radius * Math.sin(a))));
    }
    Geometry hull =
        new ConvexHull(points.toArray(Coordinate[]::new), CanonicalGrid.FACTORY).getConvexHull();
    return hull instanceof Polygon p ? p : rectangle();
  }

  Polygon star() {
    GridPoint c = centre();
    double radius = between(3_000, 300_000);
    int k = between(5, 20);
    double[] angles = new double[k];
    for (int i = 0; i < k; i++) {
      angles[i] = r.nextDouble() * 2 * Math.PI;
    }
    java.util.Arrays.sort(angles);
    List<GridPoint> ring = new ArrayList<>();
    for (double a : angles) {
      double rr = radius * (0.25 + 0.75 * r.nextDouble());
      ring.add(
          new GridPoint(
              c.x() + Math.round(rr * Math.cos(a)), c.y() + Math.round(rr * Math.sin(a))));
    }
    return polygon(ring);
  }

  Polygon lShape(boolean rotated) {
    long w = between(2_000L, 300_000L);
    long h = between(2_000L, 300_000L);
    long w2 = between(w / 5, 4 * w / 5);
    long h2 = between(h / 5, 4 * h / 5);
    long[][] local = {{0, 0}, {w, 0}, {w, h2}, {w2, h2}, {w2, h}, {0, h}};
    return transformed(local, rotated ? r.nextDouble() * 2 * Math.PI : 0);
  }

  Polygon rectangle() {
    long w = between(1_000L, 300_000L);
    long h = between(1_000L, 300_000L);
    long[][] local = {{0, 0}, {w, 0}, {w, h}, {0, h}};
    return transformed(local, 0);
  }

  /** Long and thin: a rectangle or a triangle 2 to 40 mm wide, at any angle. */
  Polygon thin() {
    long length = between(20_000L, 400_000L);
    long width = between(2L, 40L);
    long[][] local =
        r.nextBoolean()
            ? new long[][] {{0, 0}, {length, 0}, {length, width}, {0, width}}
            : new long[][] {{0, 0}, {length, 0}, {length / 2, width}};
    return transformed(local, r.nextDouble() * 2 * Math.PI);
  }

  private Polygon transformed(long[][] local, double angle) {
    GridPoint c = centre();
    double cos = Math.cos(angle);
    double sin = Math.sin(angle);
    List<GridPoint> ring = new ArrayList<>();
    for (long[] p : local) {
      long x = angle == 0 ? p[0] : Math.round(p[0] * cos - p[1] * sin);
      long y = angle == 0 ? p[1] : Math.round(p[0] * sin + p[1] * cos);
      ring.add(new GridPoint(c.x() + x, c.y() + y));
    }
    return polygon(ring);
  }

  /**
   * The input as a client might send it: up to 0.6 mm of noise per axis (so snapping moves or
   * merges positions), random start, random direction, and some repeated positions.
   */
  Polygon perturbed(Polygon onGrid) {
    Coordinate[] cs = onGrid.getExteriorRing().getCoordinates();
    List<Coordinate> open = new ArrayList<>();
    for (int i = 0; i + 1 < cs.length; i++) {
      double nx = r.nextInt(4) == 0 ? 0 : (r.nextDouble() - 0.5) * 0.0012;
      double ny = r.nextInt(4) == 0 ? 0 : (r.nextDouble() - 0.5) * 0.0012;
      Coordinate c = new Coordinate(cs[i].x + nx, cs[i].y + ny);
      open.add(c);
      if (r.nextInt(8) == 0) {
        open.add(new Coordinate(c));
      }
    }
    if (r.nextBoolean()) {
      java.util.Collections.reverse(open);
    }
    java.util.Collections.rotate(open, r.nextInt(open.size()));
    open.add(new Coordinate(open.get(0)));
    return new org.locationtech.jts.geom.GeometryFactory(
            new org.locationtech.jts.geom.PrecisionModel(), CanonicalGrid.SRID)
        .createPolygon(open.toArray(Coordinate[]::new));
  }

  // ---- lines --------------------------------------------------------------------------------

  /** A cut line for the parent, in one of several modes. */
  LineString line(ValidPolygon parent) {
    List<GridPoint> ring = parent.ring();
    Envelope env = parent.polygon().getEnvelopeInternal();
    long reach =
        Math.round(Math.hypot(env.getWidth(), env.getHeight()) * CanonicalGrid.SCALE) + 1_000;
    int n = ring.size();
    int mode = r.nextInt(7);
    if (mode <= 1) {
      // Through a random interior point at a random angle.
      GridPoint p = interiorPoint(parent);
      double a = r.nextDouble() * Math.PI;
      long dx = Math.round(reach * Math.cos(a));
      long dy = Math.round(reach * Math.sin(a));
      return line(new GridPoint(p.x() - dx, p.y() - dy), new GridPoint(p.x() + dx, p.y() + dy));
    }
    if (mode == 2) {
      // Through a vertex, exactly.
      return lineThrough(ring.get(r.nextInt(n)), reach);
    }
    if (mode == 3) {
      // Along an edge.
      int i = r.nextInt(n);
      return extended(ring.get(i), ring.get((i + 1) % n));
    }
    if (mode == 4) {
      // Through two vertices (a diagonal or an edge).
      GridPoint a = ring.get(r.nextInt(n));
      GridPoint b = ring.get(r.nextInt(n));
      return a.equals(b) ? lineThrough(a, reach) : extended(a, b);
    }
    if (mode == 5) {
      // Between two points on the boundary, as a user clicking on edges.
      return line(boundaryPoint(ring), boundaryPoint(ring));
    }
    // From a vertex (endpoint on the boundary) through an interior point and beyond.
    GridPoint v = ring.get(r.nextInt(n));
    GridPoint p = interiorPoint(parent);
    long dx = p.x() - v.x();
    long dy = p.y() - v.y();
    long k = reach / Math.max(1, Math.max(Math.abs(dx), Math.abs(dy))) + 2;
    return line(v, new GridPoint(v.x() + k * dx, v.y() + k * dy));
  }

  /** One to four lines; sometimes several through one interior grid point. */
  List<LineString> plan(ValidPolygon parent) {
    int count = between(1, 4);
    List<LineString> lines = new ArrayList<>();
    if (count >= 2 && r.nextInt(3) == 0) {
      GridPoint p = interiorPoint(parent);
      Envelope env = parent.polygon().getEnvelopeInternal();
      long reach =
          Math.round(Math.hypot(env.getWidth(), env.getHeight()) * CanonicalGrid.SCALE) + 1_000;
      for (int i = 0; i < count; i++) {
        lines.add(lineThrough(p, reach));
      }
      return lines;
    }
    for (int i = 0; i < count; i++) {
      lines.add(line(parent));
    }
    return lines;
  }

  /** One to three axis-parallel lines across the parent's envelope at grid coordinates. */
  List<LineString> axisPlan(ValidPolygon parent) {
    Envelope env = parent.polygon().getEnvelopeInternal();
    long minX = Math.round(env.getMinX() * CanonicalGrid.SCALE);
    long maxX = Math.round(env.getMaxX() * CanonicalGrid.SCALE);
    long minY = Math.round(env.getMinY() * CanonicalGrid.SCALE);
    long maxY = Math.round(env.getMaxY() * CanonicalGrid.SCALE);
    int count = between(1, 3);
    List<LineString> lines = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      if (r.nextBoolean()) {
        long y = between(minY + 1, maxY - 1);
        lines.add(line(new GridPoint(minX - 1_000, y), new GridPoint(maxX + 1_000, y)));
      } else {
        long x = between(minX + 1, maxX - 1);
        lines.add(line(new GridPoint(x, minY - 1_000), new GridPoint(x, maxY + 1_000)));
      }
    }
    return lines;
  }

  /**
   * A cut polyline of 2 to 8 positions: ends well outside the parent or on its boundary, bend
   * points inside it, anywhere in its envelope (so in concave parents some leave and re-enter), at
   * vertices or on edges; sometimes closed, folded back, with a repeated position or all positions
   * equal.
   */
  LineString polyline(ValidPolygon parent) {
    List<GridPoint> ring = parent.ring();
    Envelope env = parent.polygon().getEnvelopeInternal();
    long reach =
        Math.round(Math.hypot(env.getWidth(), env.getHeight()) * CanonicalGrid.SCALE) + 1_000;
    GridPoint centre = GridPoint.snap(env.centre());
    List<GridPoint> points = new ArrayList<>();
    points.add(r.nextInt(5) == 0 ? boundaryPoint(ring) : outside(centre, reach));
    int bends = between(0, 6);
    for (int i = 0; i < bends; i++) {
      int mode = r.nextInt(10);
      if (mode <= 5) {
        points.add(interiorPoint(parent));
      } else if (mode <= 7) {
        points.add(
            GridPoint.snap(
                new Coordinate(
                    env.getMinX() + r.nextDouble() * env.getWidth(),
                    env.getMinY() + r.nextDouble() * env.getHeight())));
      } else if (mode == 8) {
        points.add(ring.get(r.nextInt(ring.size())));
      } else {
        points.add(boundaryPoint(ring));
      }
    }
    points.add(r.nextInt(5) == 0 ? boundaryPoint(ring) : outside(centre, reach));
    if (r.nextInt(3) > 0) {
      // Mostly bends in order along the line from start to end, as a user draws one.
      GridPoint s = points.get(0);
      GridPoint e = points.get(points.size() - 1);
      List<GridPoint> middle = new ArrayList<>(points.subList(1, points.size() - 1));
      middle.sort(
          java.util.Comparator.comparingLong(
              q -> (q.x() - s.x()) * (e.x() - s.x()) + (q.y() - s.y()) * (e.y() - s.y())));
      for (int i = 0; i < middle.size(); i++) {
        points.set(i + 1, middle.get(i));
      }
    }
    int odd = r.nextInt(40);
    if (odd == 0) {
      points.set(points.size() - 1, points.get(0)); // closed
    } else if (odd == 1 && points.size() >= 3) {
      int i = r.nextInt(points.size() - 1);
      points.add(i + 1, points.get(i)); // repeated position
    } else if (odd == 2 && points.size() >= 3) {
      points.add(points.get(points.size() - 3)); // back over an earlier position
    } else if (odd == 3) {
      java.util.Collections.fill(points, points.get(0)); // all positions equal
    }
    return line(points.toArray(GridPoint[]::new));
  }

  /** One to three polylines. */
  List<LineString> polylinePlan(ValidPolygon parent) {
    int count = between(1, 3);
    List<LineString> lines = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      lines.add(polyline(parent));
    }
    return lines;
  }

  private GridPoint outside(GridPoint centre, long reach) {
    double a = r.nextDouble() * 2 * Math.PI;
    return new GridPoint(
        centre.x() + Math.round(reach * Math.cos(a)), centre.y() + Math.round(reach * Math.sin(a)));
  }

  private LineString lineThrough(GridPoint v, long reach) {
    long dx;
    long dy;
    do {
      dx = between(-50, 50);
      dy = between(-50, 50);
    } while (dx == 0 && dy == 0);
    long k = reach / Math.max(Math.abs(dx), Math.abs(dy)) + 1;
    return line(
        new GridPoint(v.x() - k * dx, v.y() - k * dy),
        new GridPoint(v.x() + k * dx, v.y() + k * dy));
  }

  private LineString extended(GridPoint a, GridPoint b) {
    long dx = b.x() - a.x();
    long dy = b.y() - a.y();
    return line(new GridPoint(a.x() - dx, a.y() - dy), new GridPoint(b.x() + dx, b.y() + dy));
  }

  GridPoint interiorPoint(ValidPolygon parent) {
    Polygon p = parent.polygon();
    Envelope env = p.getEnvelopeInternal();
    for (int i = 0; i < 100; i++) {
      double x = env.getMinX() + r.nextDouble() * env.getWidth();
      double y = env.getMinY() + r.nextDouble() * env.getHeight();
      GridPoint g = GridPoint.snap(new Coordinate(x, y));
      if (p.contains(CanonicalGrid.FACTORY.createPoint(g.toCoordinate()))) {
        return g;
      }
    }
    return GridPoint.snap(p.getInteriorPoint().getCoordinate());
  }

  private GridPoint boundaryPoint(List<GridPoint> ring) {
    int i = r.nextInt(ring.size());
    GridPoint a = ring.get(i);
    GridPoint b = ring.get((i + 1) % ring.size());
    double t = r.nextDouble();
    return new GridPoint(
        a.x() + Math.round(t * (b.x() - a.x())), a.y() + Math.round(t * (b.y() - a.y())));
  }

  // ---- building -----------------------------------------------------------------------------

  static Coordinate mm(long x, long y) {
    return new GridPoint(x, y).toCoordinate();
  }

  static Polygon polygon(List<GridPoint> openRing) {
    Coordinate[] cs = new Coordinate[openRing.size() + 1];
    for (int i = 0; i < openRing.size(); i++) {
      cs[i] = openRing.get(i).toCoordinate();
    }
    cs[openRing.size()] = openRing.get(0).toCoordinate();
    return CanonicalGrid.FACTORY.createPolygon(cs);
  }

  static LineString line(GridPoint... points) {
    Coordinate[] cs = new Coordinate[points.length];
    for (int i = 0; i < points.length; i++) {
      cs[i] = points[i].toCoordinate();
    }
    return CanonicalGrid.FACTORY.createLineString(cs);
  }
}
