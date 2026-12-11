package be.kristofs.parcels.core.geometry;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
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
   * The most parts of one segment inside the parcel, in exact integer arithmetic on the millimetre
   * coordinates (independent of core): the segment is cut at every boundary contact, and the
   * stretches between cuts whose midpoint is in the interior are counted (a touch from inside
   * splits a part in two). Doubles are not enough here: a part can be a fraction of a micrometre
   * long.
   */
  private static int mostInsideParts(Polygon p, LineString line) {
    Coordinate[] cs = line.getCoordinates();
    Coordinate[] ring = p.getExteriorRing().getCoordinates();
    int most = 0;
    for (int i = 0; i + 1 < cs.length; i++) {
      most = Math.max(most, insideParts(cs[i], cs[i + 1], ring));
    }
    return most;
  }

  /** A parameter t = num / den on a segment, den > 0. */
  private record T(BigInteger num, BigInteger den) implements Comparable<T> {
    static T of(BigInteger num, BigInteger den) {
      return den.signum() < 0 ? new T(num.negate(), den.negate()) : new T(num, den);
    }

    boolean inUnit() {
      return num.signum() >= 0 && num.compareTo(den) <= 0;
    }

    @Override
    public int compareTo(T o) {
      return num.multiply(o.den).compareTo(o.num.multiply(den));
    }
  }

  private static BigInteger big(double v) {
    return BigInteger.valueOf(Math.round(v));
  }

  private static BigInteger cross(
      BigInteger ox, BigInteger oy, BigInteger ax, BigInteger ay, BigInteger bx, BigInteger by) {
    return ax.subtract(ox)
        .multiply(by.subtract(oy))
        .subtract(ay.subtract(oy).multiply(bx.subtract(ox)));
  }

  private static int insideParts(Coordinate a, Coordinate b, Coordinate[] ring) {
    BigInteger ax = big(a.x);
    BigInteger ay = big(a.y);
    BigInteger dx = big(b.x).subtract(ax);
    BigInteger dy = big(b.y).subtract(ay);
    List<T> ts =
        new ArrayList<>(
            List.of(T.of(BigInteger.ZERO, BigInteger.ONE), T.of(BigInteger.ONE, BigInteger.ONE)));
    for (int j = 0; j + 1 < ring.length; j++) {
      BigInteger cx = big(ring[j].x);
      BigInteger cy = big(ring[j].y);
      BigInteger ex = big(ring[j + 1].x).subtract(cx);
      BigInteger ey = big(ring[j + 1].y).subtract(cy);
      BigInteger den = dx.multiply(ey).subtract(dy.multiply(ex));
      BigInteger acx = cx.subtract(ax);
      BigInteger acy = cy.subtract(ay);
      if (den.signum() != 0) {
        T t = T.of(acx.multiply(ey).subtract(acy.multiply(ex)), den);
        T u = T.of(acx.multiply(dy).subtract(acy.multiply(dx)), den);
        if (t.inUnit() && u.inUnit()) {
          ts.add(t);
        }
      } else if (acx.multiply(dy).subtract(acy.multiply(dx)).signum() == 0) {
        // Collinear: the edge's ends, where they lie on the segment, bound a boundary stretch.
        BigInteger len = dx.multiply(dx).add(dy.multiply(dy));
        for (BigInteger[] v :
            List.of(new BigInteger[] {acx, acy}, new BigInteger[] {acx.add(ex), acy.add(ey)})) {
          T t = T.of(v[0].multiply(dx).add(v[1].multiply(dy)), len);
          if (t.inUnit()) {
            ts.add(t);
          }
        }
      }
    }
    ts.sort(null);
    int inside = 0;
    for (int k = 0; k + 1 < ts.size(); k++) {
      T t0 = ts.get(k);
      T t1 = ts.get(k + 1);
      if (t0.compareTo(t1) == 0) {
        continue;
      }
      // Midpoint m = (t0 + t1) / 2 = mn / md; the point is (ax*md + mn*dx, ay*md + mn*dy) / md.
      BigInteger mn = t0.num.multiply(t1.den).add(t1.num.multiply(t0.den));
      BigInteger md = t0.den.multiply(t1.den).shiftLeft(1);
      BigInteger qx = ax.multiply(md).add(mn.multiply(dx));
      BigInteger qy = ay.multiply(md).add(mn.multiply(dy));
      if (strictlyInside(qx, qy, md, ring)) {
        inside++;
      }
    }
    return inside;
  }

  /**
   * Whether (qx / s, qy / s) is in the interior of the ring (s > 0): not on an edge, odd crossings.
   */
  private static boolean strictlyInside(
      BigInteger qx, BigInteger qy, BigInteger s, Coordinate[] ring) {
    boolean in = false;
    for (int j = 0; j + 1 < ring.length; j++) {
      BigInteger x1 = big(ring[j].x).multiply(s);
      BigInteger y1 = big(ring[j].y).multiply(s);
      BigInteger x2 = big(ring[j + 1].x).multiply(s);
      BigInteger y2 = big(ring[j + 1].y).multiply(s);
      if (cross(x1, y1, x2, y2, qx, qy).signum() == 0
          && qx.compareTo(x1.min(x2)) >= 0
          && qx.compareTo(x1.max(x2)) <= 0
          && qy.compareTo(y1.min(y2)) >= 0
          && qy.compareTo(y1.max(y2)) <= 0) {
        return false;
      }
      if ((y1.compareTo(qy) > 0) != (y2.compareTo(qy) > 0)) {
        // qx < x1 + (qy - y1) * (x2 - x1) / (y2 - y1)
        BigInteger lhs = qx.subtract(x1).multiply(y2.subtract(y1));
        BigInteger rhs = qy.subtract(y1).multiply(x2.subtract(x1));
        int cmp = lhs.compareTo(rhs);
        if (y2.subtract(y1).signum() < 0) {
          cmp = -cmp;
        }
        if (cmp < 0) {
          in = !in;
        }
      }
    }
    return in;
  }
}
