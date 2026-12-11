package be.kristofs.parcels.core.geometry;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.CoordinateArrays;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;

/**
 * Polyline cut lines (contract v0.4.0) against an independent JTS oracle: the parent's boundary
 * noded with the unsnapped lines and polygonized, faces inside the parent counted and measured.
 */
class PolylinePropertyTest {

  private static final GeometryRules RULES = CutPropertyTest.RULES;

  /**
   * One random polyline across a random valid parent. Refusal codes match what JTS sees ({@code
   * cut-self-intersects}: not simple or closed; {@code cut-endpoint-inside}: an end in the
   * interior; {@code cut-along-edge}: a shared stretch with the boundary; {@code
   * cut-misses-parcel}: one face; {@code cut-more-than-two-pieces}: three or more), every other
   * outcome has two faces; an accepted cut has the split invariants, two pieces, and piece areas
   * within the snap bound of the oracle's faces.
   */
  @ParameterizedTest(name = "seed {0}")
  @MethodSource("be.kristofs.parcels.core.geometry.PropertySupport#seeds")
  void singlePolyline(long seed) {
    Map<String, Integer> outcomes = new TreeMap<>();
    for (int i = 0; i < PropertySupport.CASES_PER_SEED; i++) {
      Gen gen = new Gen(PropertySupport.caseRandom(seed, i));
      ValidPolygon parent = gen.validPolygon(RULES);
      LineString line = gen.polyline(parent);
      PropertySupport.Case c =
          new PropertySupport.Case(seed, i).with("parent", parent.polygon()).with("line", line);
      SplitOutcome outcome = SplitPlanner.cut(parent, line, RULES);
      String code =
          outcome instanceof SplitOutcome.Rejected r
              ? r.reason().code()
              : SplitReason.CUT_MISSES_PARCEL;
      String key = outcome instanceof SplitOutcome.Split ? "split" : code;
      outcomes.merge(key, 1, Integer::sum);
      c.with("outcome", outcome);
      // Consecutive repeats are dropped first (fixtures 0.2.0 cutLine.repeatedPoints).
      Coordinate[] distinct =
          CoordinateArrays.removeRepeatedPoints(CutPropertyTest.mmLine(line).getCoordinates());
      Polygon p = Cutter.mmPolygon(parent.ring());
      boolean degenerate = distinct.length < 2;
      c.check(
          code.equals(SplitReason.CUT_DEGENERATE_LINE) == degenerate || key.equals("split"),
          "cut-degenerate-line exactly when all positions are equal");
      if (degenerate) {
        c.check(!key.equals("split"), "an accepted line has two distinct positions");
        continue;
      }
      LineString mm = p.getFactory().createLineString(distinct);
      boolean selfIntersects = !mm.isSimple() || mm.isClosed();
      c.check(key.equals("split") ? !selfIntersects : true, "an accepted line is simple and open");
      c.check(
          code.equals(SplitReason.CUT_SELF_INTERSECTS) == selfIntersects || key.equals("split"),
          () ->
              "cut-self-intersects exactly when JTS says not simple or closed: " + selfIntersects);
      if (selfIntersects) {
        continue;
      }
      boolean endInside = p.contains(mm.getStartPoint()) || p.contains(mm.getEndPoint());
      c.check(
          code.equals(SplitReason.CUT_ENDPOINT_INSIDE) == endInside || key.equals("split"),
          () -> "cut-endpoint-inside exactly when JTS has an end in the interior: " + endInside);
      if (endInside) {
        continue;
      }
      List<Double> faces = CutPropertyTest.oracleFaceAreas(parent, List.of(line));
      c.with("oracle faces (doubled mm²)", faces);
      switch (key) {
        case SplitReason.CUT_ALONG_EDGE ->
            c.check(mm.relate(p.getExteriorRing(), "1********"), "JTS: shares a stretch");
        case SplitReason.CUT_MISSES_PARCEL -> c.check(faces.size() == 1, "JTS: one face");
        case SplitReason.CUT_MORE_THAN_TWO_PIECES -> {
          c.check(faces.size() >= 3, "JTS: three or more faces");
          c.check(mostInsideParts(p, mm) >= 2, "JTS: a segment is inside the parcel twice");
        }
        case SplitReason.CUT_REENTERS_PARCEL -> {
          c.check(faces.size() >= 3, "JTS: three or more faces");
          c.check(mostInsideParts(p, mm) == 1, "JTS: every segment inside at most once");
        }
        case "split" -> {
          SplitOutcome.Split split = (SplitOutcome.Split) outcome;
          c.check(split.pieces().size() == 2, "exactly two pieces");
          c.check(faces.size() == 2, "JTS: two faces");
          SplitChecks.check(c, parent, split, RULES);
          checkAreas(c, split, 1, faces);
        }
        default -> {
          c.check(!mm.relate(p.getExteriorRing(), "1********"), "JTS: no shared stretch");
          c.check(faces.size() == 2, () -> "JTS: two faces for " + code);
        }
      }
    }
    System.out.println("polyline cut, seed " + seed + ": " + outcomes);
    int splits = outcomes.getOrDefault("split", 0);
    assertTrue(splits >= PropertySupport.CASES_PER_SEED / 10, () -> "too few splits: " + outcomes);
    for (String code :
        List.of(
            SplitReason.CUT_SELF_INTERSECTS,
            SplitReason.CUT_ENDPOINT_INSIDE,
            SplitReason.CUT_MISSES_PARCEL,
            SplitReason.CUT_MORE_THAN_TWO_PIECES,
            SplitReason.CUT_REENTERS_PARCEL,
            SplitReason.CUT_DEGENERATE_LINE)) {
      assertTrue(outcomes.getOrDefault(code, 0) > 0, () -> code + " not exercised: " + outcomes);
    }
  }

  /**
   * One to three random polylines as a split plan. An accepted plan has the split invariants, every
   * line alone is a valid cut, and the pieces match the oracle's faces in number and (within the
   * snap bound) in area; their exact areas sum to the parent's. {@code plan-line-invalid} names a
   * line whose own cut gives that code.
   */
  @ParameterizedTest(name = "seed {0}")
  @MethodSource("be.kristofs.parcels.core.geometry.PropertySupport#seeds")
  void polylinePlan(long seed) {
    GeometryRules noMinimum = new GeometryRules(0, 1000);
    Map<String, Integer> outcomes = new TreeMap<>();
    for (int i = 0; i < PropertySupport.CASES_PER_SEED; i++) {
      Gen gen = new Gen(PropertySupport.caseRandom(seed, i));
      ValidPolygon parent = gen.validPolygon(RULES);
      List<LineString> lines = gen.polylinePlan(parent);
      PropertySupport.Case c =
          new PropertySupport.Case(seed, i).with("parent", parent.polygon()).with("lines", lines);
      SplitOutcome outcome = SplitPlanner.plan(parent, lines, RULES);
      c.with("outcome", outcome);
      switch (outcome) {
        case SplitOutcome.Split split -> {
          outcomes.merge("split", 1, Integer::sum);
          SplitChecks.check(c, parent, split, RULES);
          for (LineString line : lines) {
            SplitOutcome alone = SplitPlanner.cut(parent, line, noMinimum);
            c.check(
                !(alone instanceof SplitOutcome.Rejected r)
                    || !PlanPropertyTest.isLineCode(r.reason().code()),
                () -> "every line alone is a valid cut: " + alone);
          }
          List<Double> faces = CutPropertyTest.oracleFaceAreas(parent, lines);
          c.with("oracle faces (doubled mm²)", faces);
          // Two exact points that snap to one grid point close the sliver between them: an oracle
          // face no larger than the snap bound may be missing from the pieces.
          List<Double> kept = new ArrayList<>(faces);
          double sliver =
              snapBound(split, lines.size(), parent.polygon().getLength() * CanonicalGrid.SCALE);
          while (kept.size() > split.pieces().size() && kept.get(0) <= sliver) {
            kept.remove(0);
          }
          c.check(
              kept.size() == split.pieces().size(),
              () -> "JTS: " + faces.size() + " faces, core " + split.pieces().size() + " pieces");
          checkAreas(c, split, lines.size(), kept);
        }
        case SplitOutcome.Rejected rejected -> {
          SplitReason reason = rejected.reason();
          outcomes.merge(reason.code(), 1, Integer::sum);
          if (reason.code().equals(SplitReason.PLAN_LINE_INVALID)) {
            Integer index = reason.lineIndex();
            int line = index == null ? 0 : index;
            c.check(index != null && reason.lineReason() != null, "lineIndex and lineReason set");
            SplitOutcome alone = SplitPlanner.cut(parent, lines.get(line), RULES);
            c.check(
                alone instanceof SplitOutcome.Rejected r
                    && r.reason().code().equals(reason.lineReason()),
                () -> "the line alone gives " + reason.lineReason() + ": " + alone);
          }
        }
      }
    }
    System.out.println("polyline plan, seed " + seed + ": " + outcomes);
    int splits = outcomes.getOrDefault("split", 0);
    assertTrue(splits >= PropertySupport.CASES_PER_SEED / 20, () -> "too few splits: " + outcomes);
  }

  /**
   * k sqrt(2)/2 (P + 2k) / 2 doubled mm² for perimeter P in mm and k snapped points: the inserted
   * ones plus each line's entry and exit, which snap but are not inserted when they land on a
   * parent vertex.
   */
  private static double snapBound(SplitOutcome.Split split, int lineCount, double perimeterMm) {
    int k = split.inserted().size() + 2 * lineCount;
    return k * SplitPlanner.MAX_SNAP_OFFSET_MM * (perimeterMm + 2.0 * k) / 2;
  }

  /**
   * Sorted piece areas against the sorted oracle faces: each within the snap bound for the piece's
   * perimeter P (moving one vertex by d changes the doubled area by at most |d| P / 2), plus a
   * float margin. The exact sum is the parent's.
   */
  private static void checkAreas(
      PropertySupport.Case c, SplitOutcome.Split split, int lineCount, List<Double> faces) {
    List<ValidPolygon> pieces = new ArrayList<>(split.pieces());
    pieces.sort((a, b) -> Long.compare(a.twiceAreaMm2(), b.twiceAreaMm2()));
    long sum = 0;
    for (int j = 0; j < pieces.size() && j < faces.size(); j++) {
      ValidPolygon piece = pieces.get(j);
      sum += piece.twiceAreaMm2();
      double bound = snapBound(split, lineCount, piece.polygon().getLength() * CanonicalGrid.SCALE);
      double diff = Math.abs(piece.twiceAreaMm2() - faces.get(j));
      int index = j;
      c.check(
          diff <= bound + 1e-9 * faces.get(j) + 1e-6,
          () -> "piece " + index + " area off the oracle by " + diff + ", bound " + bound);
    }
    long total = sum;
    c.check(
        total == split.parent().twiceAreaMm2(),
        () -> "pieces sum " + total + " = parent " + split.parent().twiceAreaMm2());
  }

  /**
   * The most parts of one segment inside the parcel, by JTS in doubles: the segment is cut where
   * JTS intersects it with the boundary, and the stretches between cuts whose midpoint is in the
   * interior are counted (a touch from inside splits a part in two).
   */
  private static int mostInsideParts(Polygon p, LineString line) {
    Coordinate[] cs = line.getCoordinates();
    org.locationtech.jts.geom.Geometry ring = p.getExteriorRing();
    int most = 0;
    for (int i = 0; i + 1 < cs.length; i++) {
      Coordinate a = cs[i];
      Coordinate b = cs[i + 1];
      double dx = b.x - a.x;
      double dy = b.y - a.y;
      List<Double> ts = new ArrayList<>(List.of(0.0, 1.0));
      for (Coordinate h :
          line.getFactory()
              .createLineString(new Coordinate[] {a, b})
              .intersection(ring)
              .getCoordinates()) {
        ts.add(((h.x - a.x) * dx + (h.y - a.y) * dy) / (dx * dx + dy * dy));
      }
      ts.sort(Double::compare);
      int inside = 0;
      for (int k = 0; k + 1 < ts.size(); k++) {
        double t0 = ts.get(k);
        double t1 = ts.get(k + 1);
        if (t1 - t0 < 1e-9) {
          continue;
        }
        double t = (t0 + t1) / 2;
        if (p.contains(line.getFactory().createPoint(new Coordinate(a.x + t * dx, a.y + t * dy)))) {
          inside++;
        }
      }
      most = Math.max(most, inside);
    }
    return most;
  }
}
