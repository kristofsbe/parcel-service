package be.kristofs.parcels.core.geometry;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.operation.valid.IsValidOp;

/**
 * Cuts a parent ring with lines, exactly as parcel-editor's fixtures v0.1.2 describe ({@code
 * grid.json} {@code snapping}, {@code sharedEdgeRule}, {@code splitConservation}).
 *
 * <ol>
 *   <li>Each line on its own: its intersections with the boundary are computed exactly (rational
 *       parameters), and the stretches between them are classified inside or outside.
 *   <li>Every exact point where a cut meets the boundary or another cut is snapped once (per axis
 *       floor(v + 1/2)); points at existing vertices are used as they are.
 *   <li>The snapped vertex goes into the parent edge and into every neighbour edge that contains
 *       the exact point strictly inside. A parent edge that gets a vertex is first conformed with
 *       every neighbour edge it partly shares: the end points of the shared part are inserted into
 *       both edges.
 *   <li>The pieces are the faces of the parent ring plus the snapped cut paths. Afterwards every
 *       ring must be valid and no two interiors may intersect, otherwise {@code cut-snap-invalid}.
 * </ol>
 */
final class Cutter {

  private Cutter() {}

  /** Plain floating factory for exact checks on integer millimetre coordinates. */
  private static final GeometryFactory MM = new GeometryFactory(new PrecisionModel(), 0);

  record Line(GridPoint a, GridPoint b) {}

  /** The single inside stretch of a valid cut line, from parameter tIn to tOut along a-b. */
  record Chord(Line line, Rational tIn, Rational tOut) {
    RationalPoint in() {
      return RationalPoint.along(line.a(), line.b(), tIn);
    }

    RationalPoint out() {
      return RationalPoint.along(line.a(), line.b(), tOut);
    }
  }

  /** A refusal: code and message. */
  record Refusal(String code, String message) {}

  /** Result of checking one line: a refusal or the chord. */
  sealed interface LineCheck permits LineRefused, LineOk {}

  record LineRefused(Refusal refusal) implements LineCheck {}

  record LineOk(Chord chord) implements LineCheck {}

  /** Result of building the pieces. */
  sealed interface Build permits BuildRefused, Built {}

  record BuildRefused(Refusal refusal) implements Build {}

  /**
   * The cut parcel set.
   *
   * @param pieces canonical rings, sorted
   * @param parent the parent ring with every inserted vertex (same start and direction)
   * @param inserted snapped points the cuts added (boundary and crossings), sorted x then y
   * @param edgeInsertions per original parent edge index, the snapped points inserted into it
   * @param neighbours neighbour rings after insertion (input start and direction)
   * @param changed per neighbour, whether it got a vertex
   */
  record Built(
      List<List<GridPoint>> pieces,
      List<GridPoint> parent,
      List<GridPoint> inserted,
      Map<Integer, List<GridPoint>> edgeInsertions,
      List<List<GridPoint>> neighbours,
      List<Boolean> changed)
      implements Build {}

  private record Stop(Rational t, GridPoint point) {}

  // ---- one line ------------------------------------------------------------------------------

  /** The cut checks after the coordinate checks, in checkOrder. */
  static LineCheck check(List<GridPoint> ring, Line line) {
    GridPoint a = line.a();
    GridPoint b = line.b();
    if (a.equals(b)) {
      return refused(SplitReason.CUT_DEGENERATE_LINE, "both endpoints are the same point");
    }
    if (Exact.strictlyInside(a, ring) || Exact.strictlyInside(b, ring)) {
      return refused(
          SplitReason.CUT_ENDPOINT_INSIDE,
          "a cut endpoint lies inside the parcel; endpoints must be outside or on the boundary");
    }
    int n = ring.size();
    for (int i = 0; i < n; i++) {
      if (Exact.collinearOverlap(a, b, ring.get(i), ring.get((i + 1) % n))) {
        return refused(SplitReason.CUT_ALONG_EDGE, "the line runs along a boundary edge");
      }
    }
    TreeSet<Rational> stops = new TreeSet<>();
    stops.add(Rational.ZERO);
    stops.add(Rational.ONE);
    for (int i = 0; i < n; i++) {
      GridPoint e1 = ring.get(i);
      GridPoint e2 = ring.get((i + 1) % n);
      if (!Exact.segmentsIntersect(a, b, e1, e2)) {
        continue;
      }
      int o1 = Exact.orient(a, b, e1);
      int o2 = Exact.orient(a, b, e2);
      int o3 = Exact.orient(e1, e2, a);
      int o4 = Exact.orient(e1, e2, b);
      if (o1 == 0 && Exact.onClosedSegment(e1, a, b)) {
        stops.add(parameter(a, b, e1));
      }
      if (o2 == 0 && Exact.onClosedSegment(e2, a, b)) {
        stops.add(parameter(a, b, e2));
      }
      if (o1 * o2 < 0 && o3 * o4 < 0) {
        long num = Exact.cross(e1.x() - a.x(), e1.y() - a.y(), e2.x() - e1.x(), e2.y() - e1.y());
        long den = Exact.cross(b.x() - a.x(), b.y() - a.y(), e2.x() - e1.x(), e2.y() - e1.y());
        stops.add(Rational.of(num, den));
      }
    }
    List<Rational> ts = new ArrayList<>(stops);
    Rational tIn = null;
    Rational tOut = null;
    int inside = 0;
    for (int k = 0; k + 1 < ts.size(); k++) {
      RationalPoint mid = RationalPoint.along(a, b, ts.get(k).midpoint(ts.get(k + 1)));
      if (Exact.insideByCrossing(mid, ring)) {
        inside++;
        tIn = ts.get(k);
        tOut = ts.get(k + 1);
      }
    }
    if (inside == 0 || tIn == null || tOut == null) {
      return refused(SplitReason.CUT_MISSES_PARCEL, "the line does not pass through the parcel");
    }
    if (inside > 1) {
      return refused(
          SplitReason.CUT_MORE_THAN_TWO_PIECES,
          "the line passes through the parcel " + inside + " times; one line must give two pieces");
    }
    return new LineOk(new Chord(line, tIn, tOut));
  }

  private static Rational parameter(GridPoint a, GridPoint b, GridPoint p) {
    long dx = b.x() - a.x();
    long dy = b.y() - a.y();
    return Rational.of(Exact.dot(p.x() - a.x(), p.y() - a.y(), dx, dy), Exact.dot(dx, dy, dx, dy));
  }

  /** Two chords cut along the same stretch: collinear and overlapping over a positive length. */
  static boolean sameChord(Chord c1, Chord c2) {
    GridPoint a = c1.line().a();
    GridPoint b = c1.line().b();
    if (Exact.orient(a, b, c2.line().a()) != 0 || Exact.orient(a, b, c2.line().b()) != 0) {
      return false;
    }
    Rational u1 = c2.in().parameterOn(a, b);
    Rational u2 = c2.out().parameterOn(a, b);
    Rational lo = max(c1.tIn(), min(u1, u2));
    Rational hi = min(c1.tOut(), max(u1, u2));
    return lo.compareTo(hi) < 0;
  }

  // ---- all lines -----------------------------------------------------------------------------

  /** Cuts the ring with valid chords; neighbours are rings in any direction. */
  static Build build(List<GridPoint> ring, List<Chord> chords, List<List<GridPoint>> neighbours) {
    int n = ring.size();
    Map<RationalPoint, GridPoint> snapped = new HashMap<>();
    List<List<Stop>> paths = new ArrayList<>();
    for (int k = 0; k < chords.size(); k++) {
      paths.add(new ArrayList<>());
    }
    Set<RationalPoint> boundaryPoints = new java.util.LinkedHashSet<>();
    for (int k = 0; k < chords.size(); k++) {
      Chord c = chords.get(k);
      RationalPoint in = c.in();
      RationalPoint out = c.out();
      paths.get(k).add(new Stop(c.tIn(), snapped.computeIfAbsent(in, RationalPoint::snapped)));
      paths.get(k).add(new Stop(c.tOut(), snapped.computeIfAbsent(out, RationalPoint::snapped)));
      boundaryPoints.add(in);
      boundaryPoints.add(out);
    }
    Set<GridPoint> inserted = new TreeSet<>(GridPoint.LEXICOGRAPHIC);
    for (int k = 0; k < chords.size(); k++) {
      for (int l = k + 1; l < chords.size(); l++) {
        crossing(chords.get(k), chords.get(l), k, l, paths, snapped, inserted);
      }
    }

    Set<GridPoint> parentVertices = new HashSet<>(ring);
    List<List<Stop>> parentStops = emptyLists(n);
    boolean[] edgeGotVertex = new boolean[n];
    Map<Integer, List<GridPoint>> edgeInsertions = new LinkedHashMap<>();
    List<List<List<Stop>>> neighbourStops = new ArrayList<>();
    for (List<GridPoint> nb : neighbours) {
      neighbourStops.add(emptyLists(nb.size()));
    }
    for (RationalPoint e : boundaryPoints) {
      GridPoint exactGrid = e.asGridPoint();
      // At an existing parent vertex the point is used as is: the parent gets nothing, but a
      // neighbour edge that strictly contains it still gets it (fixtures v0.1.2).
      boolean atVertex = exactGrid != null && parentVertices.contains(exactGrid);
      GridPoint s = snapped.computeIfAbsent(e, RationalPoint::snapped);
      for (int i = 0; i < n && !atVertex; i++) {
        GridPoint p = ring.get(i);
        GridPoint q = ring.get((i + 1) % n);
        if (e.strictlyInside(p, q) && !s.equals(p) && !s.equals(q)) {
          parentStops.get(i).add(new Stop(e.parameterOn(p, q), s));
          edgeGotVertex[i] = true;
          edgeInsertions.computeIfAbsent(i, key -> new ArrayList<>()).add(s);
          inserted.add(s);
        }
      }
      for (int m = 0; m < neighbours.size(); m++) {
        List<GridPoint> nb = neighbours.get(m);
        for (int j = 0; j < nb.size(); j++) {
          GridPoint p = nb.get(j);
          GridPoint q = nb.get((j + 1) % nb.size());
          if (e.strictlyInside(p, q)) {
            neighbourStops.get(m).get(j).add(new Stop(e.parameterOn(p, q), s));
          }
        }
      }
    }
    // Conform partly shared edges of every parent edge that got a snapped vertex.
    for (int i = 0; i < n; i++) {
      if (!edgeGotVertex[i]) {
        continue;
      }
      GridPoint p = ring.get(i);
      GridPoint q = ring.get((i + 1) % n);
      for (int m = 0; m < neighbours.size(); m++) {
        List<GridPoint> nb = neighbours.get(m);
        for (int j = 0; j < nb.size(); j++) {
          GridPoint r = nb.get(j);
          GridPoint s = nb.get((j + 1) % nb.size());
          if (!Exact.collinearOverlap(p, q, r, s)) {
            continue;
          }
          for (GridPoint v : List.of(r, s)) {
            if (Exact.strictlyInsideSegment(v, p, q)) {
              parentStops.get(i).add(new Stop(RationalPoint.of(v).parameterOn(p, q), v));
            }
          }
          for (GridPoint v : List.of(p, q)) {
            if (Exact.strictlyInsideSegment(v, r, s)) {
              neighbourStops.get(m).get(j).add(new Stop(RationalPoint.of(v).parameterOn(r, s), v));
            }
          }
        }
      }
    }

    List<GridPoint> parent = withStops(ring, parentStops);
    List<List<GridPoint>> newNeighbours = new ArrayList<>();
    List<Boolean> changed = new ArrayList<>();
    for (int m = 0; m < neighbours.size(); m++) {
      List<GridPoint> updated = withStops(neighbours.get(m), neighbourStops.get(m));
      newNeighbours.add(updated);
      changed.add(updated.size() != neighbours.get(m).size());
    }

    // Cut paths: entry, crossings, exit, in order along each line, snapped.
    Map<Key, Boolean> edges = new LinkedHashMap<>(); // value: true for a parent boundary edge
    int pn = parent.size();
    for (int i = 0; i < pn; i++) {
      edges.put(Key.of(parent.get(i), parent.get((i + 1) % pn)), Boolean.TRUE);
    }
    for (List<Stop> path : paths) {
      path.sort(Comparator.comparing(Stop::t));
      for (int k = 0; k + 1 < path.size(); k++) {
        GridPoint u = path.get(k).point();
        GridPoint v = path.get(k + 1).point();
        if (u.equals(v)) {
          continue;
        }
        Boolean existing = edges.putIfAbsent(Key.of(u, v), Boolean.FALSE);
        if (Boolean.TRUE.equals(existing)) {
          return snapInvalid("a snapped cut runs along the boundary");
        }
      }
    }
    List<Key> all = new ArrayList<>(edges.keySet());
    for (int i = 0; i < all.size(); i++) {
      for (int j = i + 1; j < all.size(); j++) {
        if (!meetOnlyAtEndpoints(all.get(i), all.get(j))) {
          return snapInvalid("snapped cuts and edges cross or overlap");
        }
      }
    }
    Map<GridPoint, List<GridPoint>> adjacency = new LinkedHashMap<>();
    for (Map.Entry<Key, Boolean> edge : edges.entrySet()) {
      Key key = edge.getKey();
      if (!edge.getValue()) {
        BigInteger mx = BigInteger.valueOf(key.lo().x() + key.hi().x());
        BigInteger my = BigInteger.valueOf(key.lo().y() + key.hi().y());
        if (!Exact.insideByCrossing(new RationalPoint(mx, my, BigInteger.TWO), parent)) {
          return snapInvalid("a snapped cut leaves the parcel");
        }
      }
      adjacency.computeIfAbsent(key.lo(), x -> new ArrayList<>()).add(key.hi());
      adjacency.computeIfAbsent(key.hi(), x -> new ArrayList<>()).add(key.lo());
    }
    for (List<GridPoint> around : adjacency.values()) {
      if (around.size() < 2) {
        return snapInvalid("a snapped cut ends inside the parcel");
      }
    }
    List<List<GridPoint>> pieces = Faces.bounded(adjacency);

    // Every ring valid, no two interiors intersecting.
    List<List<GridPoint>> rings = new ArrayList<>(pieces);
    if (!(PolygonValidator.validateGrid(parent) instanceof Validation.Valid)) {
      return snapInvalid("the parent would be invalid after snapping");
    }
    for (List<GridPoint> piece : pieces) {
      if (!(PolygonValidator.validateGrid(piece) instanceof Validation.Valid)) {
        return snapInvalid("a piece would be invalid after snapping");
      }
    }
    for (int m = 0; m < newNeighbours.size(); m++) {
      if (changed.get(m)
          && !(PolygonValidator.validateGrid(newNeighbours.get(m)) instanceof Validation.Valid)) {
        return snapInvalid("a neighbour would be invalid after snapping");
      }
      rings.add(newNeighbours.get(m));
    }
    for (List<GridPoint> r : rings) {
      if (!new IsValidOp(ValidPolygon.toPolygon(r)).isValid()) {
        return snapInvalid("a ring would not be valid as IEEE doubles in metres");
      }
    }
    List<Polygon> mm = new ArrayList<>();
    for (List<GridPoint> r : rings) {
      mm.add(mmPolygon(r));
    }
    for (int i = 0; i < mm.size(); i++) {
      for (int j = Math.max(i + 1, pieces.size()); j < mm.size(); j++) {
        boolean bothUnchangedNeighbours =
            i >= pieces.size()
                && !changed.get(i - pieces.size())
                && !changed.get(j - pieces.size());
        if (!bothUnchangedNeighbours && interiorsIntersect(mm.get(i), mm.get(j))) {
          return snapInvalid("two rings would overlap after snapping");
        }
      }
    }

    long parentTwice = Exact.twiceSignedArea(parent);
    long piecesTwice = 0;
    for (List<GridPoint> piece : pieces) {
      piecesTwice = Math.addExact(piecesTwice, Exact.twiceSignedArea(piece));
    }
    if (piecesTwice != parentTwice) {
      throw new IllegalStateException(
          "pieces do not add up to the parent: " + piecesTwice + " != " + parentTwice);
    }
    return new Built(
        pieces, parent, List.copyOf(inserted), edgeInsertions, newNeighbours, List.copyOf(changed));
  }

  /** Records the crossing of two chords (if inside both) on both paths. */
  private static void crossing(
      Chord c1,
      Chord c2,
      int k,
      int l,
      List<List<Stop>> paths,
      Map<RationalPoint, GridPoint> snapped,
      Set<GridPoint> inserted) {
    GridPoint a = c1.line().a();
    GridPoint b = c1.line().b();
    GridPoint c = c2.line().a();
    GridPoint d = c2.line().b();
    long rx = b.x() - a.x();
    long ry = b.y() - a.y();
    long sx = d.x() - c.x();
    long sy = d.y() - c.y();
    long den = Exact.cross(rx, ry, sx, sy);
    if (den == 0) {
      return; // parallel; collinear duplicates are refused before
    }
    Rational t = Rational.of(Exact.cross(c.x() - a.x(), c.y() - a.y(), sx, sy), den);
    Rational u = Rational.of(Exact.cross(c.x() - a.x(), c.y() - a.y(), rx, ry), den);
    if (t.compareTo(c1.tIn()) < 0
        || t.compareTo(c1.tOut()) > 0
        || u.compareTo(c2.tIn()) < 0
        || u.compareTo(c2.tOut()) > 0) {
      return;
    }
    RationalPoint x = RationalPoint.along(a, b, t);
    GridPoint s = snapped.computeIfAbsent(x, RationalPoint::snapped);
    paths.get(k).add(new Stop(t, s));
    paths.get(l).add(new Stop(u, s));
    boolean atChordEnd = x.equals(c1.in()) || x.equals(c1.out());
    if (!atChordEnd) {
      inserted.add(s);
    }
  }

  private static List<GridPoint> withStops(List<GridPoint> ring, List<List<Stop>> stops) {
    List<GridPoint> out = new ArrayList<>();
    int n = ring.size();
    for (int i = 0; i < n; i++) {
      GridPoint p = ring.get(i);
      GridPoint q = ring.get((i + 1) % n);
      out.add(p);
      List<Stop> edgeStops = new ArrayList<>(stops.get(i));
      edgeStops.sort(Comparator.comparing(Stop::t));
      for (Stop s : edgeStops) {
        GridPoint v = s.point();
        if (!v.equals(q) && !v.equals(out.get(out.size() - 1))) {
          out.add(v);
        }
      }
    }
    return out;
  }

  private static <T> List<List<T>> emptyLists(int count) {
    List<List<T>> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      out.add(new ArrayList<>());
    }
    return out;
  }

  /** Undirected edge key. */
  record Key(GridPoint lo, GridPoint hi) {
    static Key of(GridPoint p, GridPoint q) {
      return GridPoint.LEXICOGRAPHIC.compare(p, q) <= 0 ? new Key(p, q) : new Key(q, p);
    }
  }

  /** Two distinct edges share at most an endpoint and do not fold onto each other there. */
  private static boolean meetOnlyAtEndpoints(Key f, Key g) {
    GridPoint shared = null;
    GridPoint fo = null;
    GridPoint go = null;
    if (f.lo().equals(g.lo())) {
      shared = f.lo();
      fo = f.hi();
      go = g.hi();
    } else if (f.lo().equals(g.hi())) {
      shared = f.lo();
      fo = f.hi();
      go = g.lo();
    } else if (f.hi().equals(g.lo())) {
      shared = f.hi();
      fo = f.lo();
      go = g.hi();
    } else if (f.hi().equals(g.hi())) {
      shared = f.hi();
      fo = f.lo();
      go = g.lo();
    }
    if (shared == null || fo == null || go == null) {
      return !Exact.segmentsIntersect(f.lo(), f.hi(), g.lo(), g.hi());
    }
    return !(Exact.orient(shared, fo, go) == 0
        && Exact.dot(
                fo.x() - shared.x(), fo.y() - shared.y(), go.x() - shared.x(), go.y() - shared.y())
            > 0);
  }

  /** A polygon in millimetre units: JTS predicates are exact on these integer doubles. */
  static Polygon mmPolygon(List<GridPoint> ring) {
    Coordinate[] cs = new Coordinate[ring.size() + 1];
    for (int i = 0; i < ring.size(); i++) {
      cs[i] = new Coordinate(ring.get(i).x(), ring.get(i).y());
    }
    cs[ring.size()] = cs[0];
    return MM.createPolygon(cs);
  }

  static boolean interiorsIntersect(Polygon a, Polygon b) {
    return a.getEnvelopeInternal().intersects(b.getEnvelopeInternal())
        && a.intersects(b)
        && !a.touches(b);
  }

  private static LineCheck refused(String code, String message) {
    return new LineRefused(new Refusal(code, message));
  }

  private static Build snapInvalid(String message) {
    return new BuildRefused(new Refusal(SplitReason.CUT_SNAP_INVALID, message));
  }

  private static Rational min(Rational a, Rational b) {
    return a.compareTo(b) <= 0 ? a : b;
  }

  private static Rational max(Rational a, Rational b) {
    return a.compareTo(b) >= 0 ? a : b;
  }
}
