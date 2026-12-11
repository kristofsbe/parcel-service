package be.kristofs.parcels.core.geometry;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;

/**
 * Cuts and split plans with the rules of parcel-editor's fixtures v0.1.2 ({@code grid.json}),
 * extended to polyline cut lines as in fixtures 0.2.0 (contract v0.4.1).
 *
 * <ul>
 *   <li>{@link #cut}: one line of 2 to {@value #MAX_LINE_POSITIONS} positions (a polyline).
 *       Refusals in checkOrder: {@code non-integer-coordinate}, {@code cut-point-count}, {@code
 *       out-of-extent}, {@code cut-degenerate-line}, {@code cut-self-intersects}, {@code
 *       cut-endpoint-inside}, {@code cut-along-edge}, {@code cut-misses-parcel}, {@code
 *       cut-more-than-two-pieces}, {@code cut-reenters-parcel}, {@code cut-snap-invalid}, {@code
 *       piece-below-minimum-area}.
 *   <li>{@link #plan}: several lines that may cross. {@code plan-empty}, {@code plan-line-invalid}
 *       (first line that is not a valid single cut of the target alone, snapping and minimum area
 *       included, with its cut code as {@code lineReason}), {@code plan-duplicate-line} (later line
 *       of a pair with the same chord; shared stretches are allowed), {@code cut-snap-invalid},
 *       {@code piece-below-minimum-area}.
 *   <li>{@link #splitInSet}: the parcel to split among the other parcels of its dataset: {@code
 *       duplicate-parcel-id}, {@code unknown-parcel}, {@code set-overlap}, then the cut order for
 *       one line, the plan order otherwise. Neighbours sharing a cut edge get the same snapped
 *       vertex ({@code sharedEdgeRule}).
 *   <li>{@link #split}: {@link #splitInSet} without neighbours.
 * </ul>
 *
 * <p>Area ({@code splitConservation}): the pieces' doubled areas sum exactly to the doubled area of
 * the returned parent (with inserted vertices). Against the original parent the change is bounded
 * by {@link #areaChangeBoundDoubledMm2}.
 */
public final class SplitPlanner {

  /**
   * Largest distance between a snapped vertex and the exact point it stands for: half a millimetre
   * per axis, so sqrt(2)/2 mm ({@code splitConservation.vsOriginalParent}).
   */
  public static final double MAX_SNAP_OFFSET_MM = Math.sqrt(2) / 2;

  /** Most positions of one cut line ({@code CutLine} in the contract). */
  public static final int MAX_LINE_POSITIONS = 64;

  private SplitPlanner() {}

  private enum Mode {
    CUT,
    PLAN
  }

  /** A single cut of the parent (no neighbours). */
  public static SplitOutcome cut(ValidPolygon parent, LineString line, GeometryRules rules) {
    return run(parent.ring(), positions(List.of(line)), List.of(), List.of(), rules, Mode.CUT);
  }

  /** A split plan of the parent (no neighbours). */
  public static SplitOutcome plan(
      ValidPolygon parent, List<LineString> lines, GeometryRules rules) {
    return run(parent.ring(), positions(lines), List.of(), List.of(), rules, Mode.PLAN);
  }

  /** Cut rules for one line, plan rules otherwise (no neighbours). */
  public static SplitOutcome split(
      ValidPolygon parent, List<LineString> lines, GeometryRules rules) {
    return run(
        parent.ring(),
        positions(lines),
        List.of(),
        List.of(),
        rules,
        lines.size() == 1 ? Mode.CUT : Mode.PLAN);
  }

  /**
   * Splits the member {@code targetId} of a parcel set; every other member is a possible neighbour
   * and is returned with the vertices it got.
   *
   * <p>Malformed members (empty, with holes, off the grid, out of the extent, or a target that is
   * not valid) are refused with {@code unknown-parcel} ({@code grid.json} {@code inputShape});
   * nothing throws on malformed input.
   */
  public static SplitOutcome splitInSet(
      List<SetMember> members, String targetId, List<LineString> lines, GeometryRules rules) {
    return inSet(
        members, targetId, positions(lines), rules, lines.size() == 1 ? Mode.CUT : Mode.PLAN);
  }

  /**
   * Like {@link #splitInSet}, but always with the split plan rules, also for a single line: a line
   * that is not a valid cut of the target alone gives {@code plan-line-invalid} with {@code
   * lineIndex} and {@code lineReason}, never a bare cut code ({@code grid.json} {@code
   * checkOrder.set} for a plan). The API's split endpoint always takes a plan, so it calls this.
   *
   * <p>Each line is given as its positions in metres, any number of them: a line of fewer than 2 or
   * more than {@value #MAX_LINE_POSITIONS} positions (one position is no JTS {@code LineString}) is
   * {@code cut-point-count}, counted before consecutive repeats are dropped.
   */
  public static SplitOutcome planInSet(
      List<SetMember> members, String targetId, List<List<Coordinate>> lines, GeometryRules rules) {
    List<Coordinate[]> positions = new ArrayList<>();
    for (List<Coordinate> line : lines) {
      positions.add(line.toArray(Coordinate[]::new));
    }
    return inSet(members, targetId, positions, rules, Mode.PLAN);
  }

  private static List<Coordinate[]> positions(List<LineString> lines) {
    List<Coordinate[]> out = new ArrayList<>();
    for (LineString line : lines) {
      out.add(line.getCoordinates());
    }
    return out;
  }

  private static SplitOutcome inSet(
      List<SetMember> members,
      String targetId,
      List<Coordinate[]> lines,
      GeometryRules rules,
      Mode mode) {
    Set<String> ids = new HashSet<>();
    for (SetMember m : members) {
      if (!ids.add(m.id())) {
        return reject(
            SplitReason.of(
                SplitReason.DUPLICATE_PARCEL_ID, "parcel id " + m.id() + " appears twice"));
      }
    }
    int target = -1;
    for (int i = 0; i < members.size(); i++) {
      if (members.get(i).id().equals(targetId)) {
        target = i;
      }
    }
    if (target < 0) {
      return reject(
          SplitReason.of(SplitReason.UNKNOWN_PARCEL, "parcel " + targetId + " is not in the set"));
    }
    List<List<GridPoint>> rings = new ArrayList<>();
    List<Polygon> mm = new ArrayList<>();
    for (SetMember m : members) {
      List<GridPoint> ring = memberRing(m.polygon());
      if (ring == null) {
        return reject(
            SplitReason.of(
                SplitReason.UNKNOWN_PARCEL,
                "parcel " + m.id() + " is not a valid parcel shape on the grid"));
      }
      rings.add(ring);
      mm.add(Cutter.mmPolygon(ring));
    }
    for (int i = 0; i < mm.size(); i++) {
      for (int j = i + 1; j < mm.size(); j++) {
        if (Cutter.interiorsIntersect(mm.get(i), mm.get(j))) {
          return reject(
              SplitReason.of(
                  SplitReason.SET_OVERLAP,
                  "parcels " + members.get(i).id() + " and " + members.get(j).id() + " overlap"));
        }
      }
    }
    if (!(PolygonValidator.validateGrid(rings.get(target)) instanceof Validation.Valid valid)) {
      return reject(
          SplitReason.of(
              SplitReason.UNKNOWN_PARCEL, "parcel " + targetId + " is not a valid parcel shape"));
    }
    List<String> neighbourIds = new ArrayList<>();
    List<List<GridPoint>> neighbours = new ArrayList<>();
    for (int i = 0; i < members.size(); i++) {
      if (i != target) {
        neighbourIds.add(members.get(i).id());
        neighbours.add(rings.get(i));
      }
    }
    return run(valid.polygon().ring(), lines, neighbourIds, neighbours, rules, mode);
  }

  private static SplitOutcome run(
      List<GridPoint> ring,
      List<Coordinate[]> lines,
      List<String> neighbourIds,
      List<List<GridPoint>> neighbours,
      GeometryRules rules,
      Mode mode) {
    List<Cutter.Chord> chords = new ArrayList<>();
    if (mode == Mode.CUT) {
      Cutter.LineCheck check = checkLine(ring, lines.get(0));
      if (check instanceof Cutter.LineRefused refused) {
        return reject(SplitReason.of(refused.refusal().code(), refused.refusal().message()));
      }
      chords.add(((Cutter.LineOk) check).chord());
    } else {
      if (lines.isEmpty()) {
        return reject(SplitReason.of(SplitReason.PLAN_EMPTY, "the split plan has no lines"));
      }
      for (int i = 0; i < lines.size(); i++) {
        // Each line on its own must be a full single cut of the target alone (no neighbours),
        // snapping and minimum area included (grid.json checkOrder: plan-line-invalid).
        SplitOutcome alone =
            run(ring, List.<Coordinate[]>of(lines.get(i)), List.of(), List.of(), rules, Mode.CUT);
        if (alone instanceof SplitOutcome.Rejected rejected) {
          SplitReason first = rejected.reasons().get(0);
          return reject(
              new SplitReason(
                  SplitReason.PLAN_LINE_INVALID,
                  "line " + i + " is not a valid cut: " + first.message(),
                  i,
                  first.code()));
        }
        chords.add(((Cutter.LineOk) checkLine(ring, lines.get(i))).chord());
      }
      for (int j = 1; j < chords.size(); j++) {
        for (int i = 0; i < j; i++) {
          if (Cutter.sameChord(chords.get(i), chords.get(j))) {
            return reject(
                new SplitReason(
                    SplitReason.PLAN_DUPLICATE_LINE,
                    "line " + j + " cuts along the same chord as line " + i,
                    j,
                    null));
          }
        }
      }
    }

    Cutter.Build build = Cutter.build(ring, chords, neighbours);
    if (build instanceof Cutter.BuildRefused refused) {
      return reject(SplitReason.of(refused.refusal().code(), refused.refusal().message()));
    }
    Cutter.Built built = (Cutter.Built) build;
    if (mode == Mode.CUT && built.pieces().size() != 2) {
      return reject(
          SplitReason.of(
              SplitReason.CUT_SNAP_INVALID,
              "after snapping the cut gives " + built.pieces().size() + " pieces"));
    }
    long min = rules.minTwiceAreaMm2();
    List<ValidPolygon> pieces = new ArrayList<>();
    for (int k = 0; k < built.pieces().size(); k++) {
      List<GridPoint> piece = built.pieces().get(k);
      long twice = Exact.twiceSignedArea(piece);
      if (twice < min) {
        return reject(
            SplitReason.of(
                SplitReason.PIECE_BELOW_MINIMUM_AREA,
                String.format(
                    Locale.ROOT,
                    "piece %d has %s m², below the minimum %s m²",
                    k,
                    Area.formatM2(twice),
                    rules.minAreaM2())));
      }
      pieces.add(valid(piece));
    }

    List<EdgeInsertion> insertions = new ArrayList<>();
    for (Map.Entry<Integer, List<GridPoint>> e :
        new java.util.TreeMap<>(built.edgeInsertions()).entrySet()) {
      GridPoint p = ring.get(e.getKey());
      GridPoint q = ring.get((e.getKey() + 1) % ring.size());
      List<GridPoint> points = new ArrayList<>(e.getValue());
      points.sort(
          Comparator.comparingLong(
              s -> Exact.dot(s.x() - p.x(), s.y() - p.y(), q.x() - p.x(), q.y() - p.y())));
      for (GridPoint s : points) {
        insertions.add(new EdgeInsertion(p.toCoordinate(), q.toCoordinate(), s.toCoordinate()));
      }
    }
    List<Coordinate> inserted = new ArrayList<>();
    for (GridPoint s : built.inserted()) {
      inserted.add(s.toCoordinate());
    }
    List<SplitOutcome.NeighbourUpdate> updates = new ArrayList<>();
    for (int m = 0; m < neighbours.size(); m++) {
      updates.add(
          new SplitOutcome.NeighbourUpdate(
              neighbourIds.get(m),
              ValidPolygon.toPolygon(built.neighbours().get(m)),
              built.changed().get(m)));
    }
    return new SplitOutcome.Split(pieces, valid(built.parent()), inserted, insertions, updates);
  }

  /** Coordinate checks, the position count, then the cut checks of {@link Cutter#check}. */
  private static Cutter.LineCheck checkLine(List<GridPoint> ring, Coordinate[] cs) {
    for (Coordinate c : cs) {
      if (!CanonicalGrid.isGridPoint(c)) {
        return new Cutter.LineRefused(
            new Cutter.Refusal(
                SplitReason.NON_INTEGER_COORDINATE,
                "a line coordinate is not a whole number of millimetres"));
      }
    }
    if (cs.length < 2 || cs.length > MAX_LINE_POSITIONS) {
      return new Cutter.LineRefused(
          new Cutter.Refusal(
              SplitReason.CUT_POINT_COUNT,
              "a cut line has "
                  + cs.length
                  + " positions; it must have 2 to "
                  + MAX_LINE_POSITIONS));
    }
    for (Coordinate c : cs) {
      if (!CanonicalGrid.inExtent(c)) {
        return new Cutter.LineRefused(
            new Cutter.Refusal(
                SplitReason.OUT_OF_EXTENT, "a line position is outside the EPSG:3812 extent"));
      }
    }
    List<GridPoint> points = new ArrayList<>(cs.length);
    for (Coordinate c : cs) {
      points.add(GridPoint.snap(c));
    }
    return Cutter.check(ring, new Cutter.Line(points));
  }

  /** The open ring of a well-formed member (one ring, grid points inside the extent), or null. */
  private static @Nullable List<GridPoint> memberRing(Polygon polygon) {
    if (polygon.isEmpty() || polygon.getNumInteriorRing() > 0) {
      return null;
    }
    Coordinate[] cs = polygon.getExteriorRing().getCoordinates();
    List<GridPoint> ring = new ArrayList<>();
    for (int i = 0; i + 1 < cs.length; i++) {
      if (!CanonicalGrid.isGridPoint(cs[i]) || !CanonicalGrid.inExtent(cs[i])) {
        return null;
      }
      ring.add(GridPoint.snap(cs[i]));
    }
    List<GridPoint> open = Exact.withoutConsecutiveDuplicatesRing(ring);
    return open.size() >= 3 ? open : null;
  }

  private static ValidPolygon valid(List<GridPoint> ring) {
    if (PolygonValidator.validateGrid(ring) instanceof Validation.Valid v) {
      return v.polygon();
    }
    throw new IllegalStateException("checked ring is not valid: " + ring);
  }

  private static SplitOutcome reject(SplitReason reason) {
    return new SplitOutcome.Rejected(List.of(reason));
  }

  /**
   * Upper bound on how much the inserted points change the parent's doubled area, in mm² ({@code
   * splitConservation.vsOriginalParent}): per original edge P-Q with k snapped vertices, {@code
   * |PQ| * sqrt(2) / 2} for k = 1 and {@code |PQ| * sqrt(2) + (k - 1) / 2} otherwise; summed over
   * edges.
   */
  public static double areaChangeBoundDoubledMm2(List<EdgeInsertion> insertions) {
    Map<List<Coordinate>, Integer> perEdge = new HashMap<>();
    for (EdgeInsertion i : insertions) {
      perEdge.merge(List.of(i.segStart(), i.segEnd()), 1, Integer::sum);
    }
    double bound = 0;
    for (Map.Entry<List<Coordinate>, Integer> e : perEdge.entrySet()) {
      double lengthMm = e.getKey().get(0).distance(e.getKey().get(1)) * CanonicalGrid.SCALE;
      int k = e.getValue();
      bound +=
          k == 1
              ? lengthMm * MAX_SNAP_OFFSET_MM
              : lengthMm * 2 * MAX_SNAP_OFFSET_MM + (k - 1) / 2.0;
    }
    return bound;
  }
}
