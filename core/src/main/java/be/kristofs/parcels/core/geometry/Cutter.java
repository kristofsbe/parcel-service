package be.kristofs.parcels.core.geometry;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.operation.valid.IsValidOp;

/**
 * Cuts a parent ring with lines, exactly as parcel-editor's fixtures v0.2.0 describe ({@code
 * grid.json} {@code snapping}, {@code sharedEdgeRule}, {@code splitConservation}).
 *
 * <ol>
 *   <li>Each line (a polyline, contract v0.4.0) on its own: the intersections of its segments with
 *       the boundary are computed exactly (rational parameters), and the stretches between them and
 *       the bend points are classified inside or outside. Bend points are grid points.
 *   <li>Every exact point where a cut segment meets the boundary or another cut is snapped once
 *       (per axis floor(v + 1/2)); points at existing vertices are used as they are.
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

  /** A cut polyline: 2 or more grid positions (bend points between the two ends). */
  record Line(List<GridPoint> points) {
    Line {
      points = List.copyOf(points);
    }

    int segments() {
      return points.size() - 1;
    }

    /**
     * The exact point at path parameter s in [0, segments]: segment floor(s) at local parameter s -
     * floor(s) (the last segment for s = segments). For a straight line s is the parameter along
     * it.
     */
    RationalPoint at(Rational s) {
      int seg = Math.min(s.floor(), segments() - 1);
      return RationalPoint.along(points.get(seg), points.get(seg + 1), s.minus(seg));
    }
  }

  /** The inside part of one segment of a chord, from local parameter lo to hi along a-b. */
  record Part(GridPoint a, GridPoint b, int seg, Rational lo, Rational hi) {}

  /** The single inside stretch of a valid cut line, from path parameter sIn to sOut. */
  record Chord(Line line, Rational sIn, Rational sOut) {
    RationalPoint in() {
      return line.at(sIn);
    }

    RationalPoint out() {
      return line.at(sOut);
    }

    /** First and last segment with an inside part. */
    int firstSegment() {
      return sIn.floor();
    }

    int lastSegment() {
      return sOut.ceil() - 1;
    }

    /** The inside part of every segment between entry and exit, in order. */
    List<Part> parts() {
      List<Part> out = new ArrayList<>();
      List<GridPoint> pts = line.points();
      for (int s = firstSegment(); s <= lastSegment(); s++) {
        Rational lo = s == firstSegment() ? sIn.minus(s) : Rational.ZERO;
        Rational hi = s == lastSegment() ? sOut.minus(s) : Rational.ONE;
        out.add(new Part(pts.get(s), pts.get(s + 1), s, lo, hi));
      }
      return out;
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
   * @param inserted points the cuts added (boundary and crossings, not bend points), sorted x then
   *     y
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

  /**
   * The cut checks after the coordinate checks, in checkOrder. Ends that stick out of the parcel
   * are ignored; between entry and exit the line must stay inside without touching the boundary.
   */
  static LineCheck check(List<GridPoint> ring, Line given) {
    // grid.json cutLine.repeatedPoints: consecutive repeats are dropped before the checks.
    List<GridPoint> pts = new ArrayList<>(given.points().size());
    for (GridPoint p : given.points()) {
      if (pts.isEmpty() || !pts.get(pts.size() - 1).equals(p)) {
        pts.add(p);
      }
    }
    if (pts.size() < 2) {
      return refused(SplitReason.CUT_DEGENERATE_LINE, "all points of the line are the same point");
    }
    Line line = new Line(pts);
    int m = line.segments();
    if (!simple(pts)) {
      return refused(
          SplitReason.CUT_SELF_INTERSECTS, "the line crosses or touches itself, or its ends meet");
    }
    if (Exact.strictlyInside(pts.get(0), ring) || Exact.strictlyInside(pts.get(m), ring)) {
      return refused(
          SplitReason.CUT_ENDPOINT_INSIDE,
          "a cut endpoint lies inside the parcel; endpoints must be outside or on the boundary");
    }
    int n = ring.size();
    for (int s = 0; s < m; s++) {
      for (int i = 0; i < n; i++) {
        if (Exact.collinearOverlap(
            pts.get(s), pts.get(s + 1), ring.get(i), ring.get((i + 1) % n))) {
          return refused(SplitReason.CUT_ALONG_EDGE, "the line runs along a boundary edge");
        }
      }
    }
    // Path parameters of every boundary contact and every position; true when on the boundary.
    TreeMap<Rational, Boolean> stops = new TreeMap<>();
    for (int s = 0; s <= m; s++) {
      stops.put(Rational.of(s, 1), Exact.onRing(pts.get(s), ring));
    }
    for (int s = 0; s < m; s++) {
      GridPoint a = pts.get(s);
      GridPoint b = pts.get(s + 1);
      for (Rational t : contacts(ring, a, b)) {
        stops.put(t.plus(s), Boolean.TRUE);
      }
    }
    // Inside stretches between stops (each within one segment); a run of them ends where the line
    // leaves or touches the boundary. One run is the chord. Runs are also counted per segment: one
    // straight segment inside twice is more than two pieces, otherwise the line re-enters.
    List<Map.Entry<Rational, Boolean>> ts = new ArrayList<>(stops.entrySet());
    Rational sIn = null;
    Rational sOut = null;
    int inside = 0;
    boolean previousInside = false;
    boolean segmentInsideTwice = false;
    int segment = -1;
    int segmentRuns = 0;
    boolean previousInSegment = false;
    for (int k = 0; k + 1 < ts.size(); k++) {
      Rational lo = ts.get(k).getKey();
      Rational hi = ts.get(k + 1).getKey();
      boolean in = Exact.insideByCrossing(line.at(lo.midpoint(hi)), ring);
      boolean atBoundary = ts.get(k).getValue();
      if (lo.floor() != segment) {
        segment = lo.floor();
        segmentRuns = 0;
        previousInSegment = false;
      }
      if (in && (!previousInSegment || atBoundary)) {
        segmentRuns++;
        segmentInsideTwice |= segmentRuns > 1;
      }
      if (in && (!previousInside || atBoundary)) {
        inside++;
        sIn = lo;
      }
      if (in) {
        sOut = hi;
      }
      previousInside = in;
      previousInSegment = in;
    }
    if (inside == 0 || sIn == null || sOut == null) {
      return refused(SplitReason.CUT_MISSES_PARCEL, "the line does not pass through the parcel");
    }
    if (inside > 1) {
      return segmentInsideTwice
          ? refused(
              SplitReason.CUT_MORE_THAN_TWO_PIECES,
              "a straight part of the line passes through the parcel more than once; one line"
                  + " must give two pieces")
          : refused(
              SplitReason.CUT_REENTERS_PARCEL,
              "the line leaves the parcel and comes back, or touches its boundary, between entry"
                  + " and exit");
    }
    return new LineOk(new Chord(line, sIn, sOut));
  }

  /** Parameters along a-b of every point where the segment meets the ring, ends excluded. */
  private static List<Rational> contacts(List<GridPoint> ring, GridPoint a, GridPoint b) {
    List<Rational> out = new ArrayList<>();
    int n = ring.size();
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
        out.add(parameter(a, b, e1));
      }
      if (o2 == 0 && Exact.onClosedSegment(e2, a, b)) {
        out.add(parameter(a, b, e2));
      }
      if (o1 * o2 < 0 && o3 * o4 < 0) {
        long num = Exact.cross(e1.x() - a.x(), e1.y() - a.y(), e2.x() - e1.x(), e2.y() - e1.y());
        long den = Exact.cross(b.x() - a.x(), b.y() - a.y(), e2.x() - e1.x(), e2.y() - e1.y());
        out.add(Rational.of(num, den));
      }
    }
    return out;
  }

  /**
   * An open polyline (no consecutive repeats) is simple: no two adjacent segments fold back onto
   * each other, and no two other segments share a point, so the ends do not meet either.
   */
  static boolean simple(List<GridPoint> pts) {
    int m = pts.size() - 1;
    for (int s = 0; s + 1 < m; s++) {
      GridPoint p = pts.get(s);
      GridPoint q = pts.get(s + 1);
      GridPoint r = pts.get(s + 2);
      if (Exact.orient(p, q, r) == 0
          && Exact.dot(p.x() - q.x(), p.y() - q.y(), r.x() - q.x(), r.y() - q.y()) > 0) {
        return false;
      }
    }
    for (int s = 0; s < m; s++) {
      for (int u = s + 2; u < m; u++) {
        if (Exact.segmentsIntersect(pts.get(s), pts.get(s + 1), pts.get(u), pts.get(u + 1))) {
          return false;
        }
      }
    }
    return true;
  }

  private static Rational parameter(GridPoint a, GridPoint b, GridPoint p) {
    long dx = b.x() - a.x();
    long dy = b.y() - a.y();
    return Rational.of(Exact.dot(p.x() - a.x(), p.y() - a.y(), dx, dy), Exact.dot(dx, dy, dx, dy));
  }

  /**
   * Two chords are the same (grid.json cutLine.splitPlan): the same inside part, from boundary
   * point through the bend points to boundary point, ignoring direction and straight-through bend
   * points. Chords that only share a stretch are not the same.
   */
  static boolean sameChord(Chord c1, Chord c2) {
    List<RationalPoint> v1 = chordVertices(c1);
    List<RationalPoint> v2 = chordVertices(c2);
    if (v1.equals(v2)) {
      return true;
    }
    Collections.reverse(v2);
    return v1.equals(v2);
  }

  /** Entry, the bend points between entry and exit that are not straight-through, exit. */
  private static List<RationalPoint> chordVertices(Chord c) {
    List<GridPoint> pts = c.line().points();
    List<RationalPoint> out = new ArrayList<>();
    out.add(c.in());
    for (int s = c.firstSegment() + 1; s <= c.lastSegment(); s++) {
      if (Exact.orient(pts.get(s - 1), pts.get(s), pts.get(s + 1)) != 0) {
        out.add(RationalPoint.of(pts.get(s)));
      }
    }
    out.add(c.out());
    return out;
  }

  private static boolean overlapAlong(Part p, Part q) {
    GridPoint a = p.a();
    GridPoint b = p.b();
    if (Exact.orient(a, b, q.a()) != 0 || Exact.orient(a, b, q.b()) != 0) {
      return false;
    }
    Rational u1 = RationalPoint.along(q.a(), q.b(), q.lo()).parameterOn(a, b);
    Rational u2 = RationalPoint.along(q.a(), q.b(), q.hi()).parameterOn(a, b);
    Rational lo = max(p.lo(), min(u1, u2));
    Rational hi = min(p.hi(), max(u1, u2));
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
      paths.get(k).add(new Stop(c.sIn(), snapped.computeIfAbsent(in, RationalPoint::snapped)));
      paths.get(k).add(new Stop(c.sOut(), snapped.computeIfAbsent(out, RationalPoint::snapped)));
      // Bend points between entry and exit are grid points: used as they are.
      for (int s = c.firstSegment() + 1; s <= c.lastSegment(); s++) {
        paths.get(k).add(new Stop(Rational.of(s, 1), c.line().points().get(s)));
      }
      boundaryPoints.add(in);
      boundaryPoints.add(out);
    }
    Set<GridPoint> inserted = new TreeSet<>(GridPoint.LEXICOGRAPHIC);
    // Bend points are input positions, not computed: an exact point at one goes into the rings but
    // is not listed as inserted.
    Set<GridPoint> bends = new HashSet<>();
    for (Chord c : chords) {
      List<GridPoint> pts = c.line().points();
      bends.addAll(pts.subList(1, pts.size() - 1));
    }
    for (int k = 0; k < chords.size(); k++) {
      for (int l = k + 1; l < chords.size(); l++) {
        for (Part p : chords.get(k).parts()) {
          for (Part q : chords.get(l).parts()) {
            crossing(chords.get(k), p, q, k, l, paths, snapped, inserted, bends);
          }
        }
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
          if (exactGrid == null || !bends.contains(exactGrid)) {
            inserted.add(s);
          }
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

    // Cut paths: entry, bend points, crossings, exit, in order along each line, snapped.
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

  /** Records the crossing of two chord parts (if inside both) on both paths. */
  private static void crossing(
      Chord c1,
      Part p,
      Part q,
      int k,
      int l,
      List<List<Stop>> paths,
      Map<RationalPoint, GridPoint> snapped,
      Set<GridPoint> inserted,
      Set<GridPoint> bends) {
    GridPoint a = p.a();
    GridPoint b = p.b();
    GridPoint c = q.a();
    GridPoint d = q.b();
    long rx = b.x() - a.x();
    long ry = b.y() - a.y();
    long sx = d.x() - c.x();
    long sy = d.y() - c.y();
    long den = Exact.cross(rx, ry, sx, sy);
    if (den == 0) {
      if (overlapAlong(p, q)) {
        // A shared stretch: the ends of each part go on the other path, so it is one edge.
        sharedEnds(q, p, k, paths, snapped);
        sharedEnds(p, q, l, paths, snapped);
      }
      return;
    }
    Rational t = Rational.of(Exact.cross(c.x() - a.x(), c.y() - a.y(), sx, sy), den);
    Rational u = Rational.of(Exact.cross(c.x() - a.x(), c.y() - a.y(), rx, ry), den);
    if (t.compareTo(p.lo()) < 0
        || t.compareTo(p.hi()) > 0
        || u.compareTo(q.lo()) < 0
        || u.compareTo(q.hi()) > 0) {
      return;
    }
    RationalPoint x = RationalPoint.along(a, b, t);
    GridPoint s = snapped.computeIfAbsent(x, RationalPoint::snapped);
    paths.get(k).add(new Stop(t.plus(p.seg()), s));
    paths.get(l).add(new Stop(u.plus(q.seg()), s));
    boolean atChordEnd = x.equals(c1.in()) || x.equals(c1.out());
    GridPoint exactGrid = x.asGridPoint();
    if (!atChordEnd && (exactGrid == null || !bends.contains(exactGrid))) {
      inserted.add(s);
    }
  }

  /** The ends of part {@code from} that lie on the collinear part {@code onto}, as stops on it. */
  private static void sharedEnds(
      Part from,
      Part onto,
      int path,
      List<List<Stop>> paths,
      Map<RationalPoint, GridPoint> snapped) {
    for (Rational t : List.of(from.lo(), from.hi())) {
      RationalPoint x = RationalPoint.along(from.a(), from.b(), t);
      Rational u = x.parameterOn(onto.a(), onto.b());
      if (u.compareTo(onto.lo()) >= 0 && u.compareTo(onto.hi()) <= 0) {
        paths
            .get(path)
            .add(new Stop(u.plus(onto.seg()), snapped.computeIfAbsent(x, RationalPoint::snapped)));
      }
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
