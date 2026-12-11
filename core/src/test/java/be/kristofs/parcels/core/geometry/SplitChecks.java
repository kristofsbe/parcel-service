package be.kristofs.parcels.core.geometry;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.operation.valid.IsValidOp;

/** Invariants every accepted split must satisfy (used by the property tests). */
final class SplitChecks {

  private SplitChecks() {}

  /**
   * Pieces valid (exact and by JTS in metres), pairwise interior-disjoint, each covered by the
   * parent with inserted vertices, areas summing exactly to it, at least the minimum area; the
   * change against the original parent within the {@code splitConservation} bound, and for edges
   * with one snapped vertex the exact check 2 * delta^2 <= |PQ|^2.
   */
  static void check(
      PropertySupport.Case c,
      ValidPolygon original,
      SplitOutcome.Split split,
      GeometryRules rules) {
    c.with("pieces", split.pieces().stream().map(ValidPolygon::polygon).toList());
    c.with("parent with inserted", split.parent().polygon());
    Polygon parentMm = Cutter.mmPolygon(split.parent().ring());
    long sum = 0;
    for (ValidPolygon p : split.pieces()) {
      sum += p.twiceAreaMm2();
      c.check(new IsValidOp(p.polygon()).isValid(), "piece valid by JTS in metres");
      c.check(p.twiceAreaMm2() >= rules.minTwiceAreaMm2(), "piece at least the minimum area");
      c.check(parentMm.covers(Cutter.mmPolygon(p.ring())), "piece covered by the parent");
    }
    long total = sum;
    c.check(
        total == split.parent().twiceAreaMm2(),
        () ->
            "pieces sum exactly to the parent: " + total + " vs " + split.parent().twiceAreaMm2());
    for (int i = 0; i < split.pieces().size(); i++) {
      for (int j = i + 1; j < split.pieces().size(); j++) {
        c.check(
            !Overlap.interiorsIntersect(
                split.pieces().get(i).polygon(), split.pieces().get(j).polygon()),
            "pieces " + i + " and " + j + " interior-disjoint");
      }
    }
    long change = Math.abs(split.parent().twiceAreaMm2() - original.twiceAreaMm2());
    double bound = SplitPlanner.areaChangeBoundDoubledMm2(split.boundaryInsertions());
    c.check(change <= bound + 1e-6, () -> "area change " + change + " <= bound " + bound);
    Map<List<GridPoint>, Integer> perEdge = new HashMap<>();
    for (EdgeInsertion e : split.boundaryInsertions()) {
      perEdge.merge(List.of(grid(e.segStart()), grid(e.segEnd())), 1, Integer::sum);
    }
    for (EdgeInsertion e : split.boundaryInsertions()) {
      GridPoint p = grid(e.segStart());
      GridPoint q = grid(e.segEnd());
      GridPoint s = grid(e.inserted());
      if (perEdge.getOrDefault(List.of(p, q), 0) == 1) {
        long delta = Math.abs(Exact.cross(p, s, q));
        long dx = q.x() - p.x();
        long dy = q.y() - p.y();
        java.math.BigInteger lhs = java.math.BigInteger.valueOf(delta).pow(2).shiftLeft(1);
        java.math.BigInteger rhs =
            java.math.BigInteger.valueOf(dx).pow(2).add(java.math.BigInteger.valueOf(dy).pow(2));
        c.check(lhs.compareTo(rhs) <= 0, "exact one-vertex bound 2 * delta^2 <= |PQ|^2");
      }
    }
  }

  static GridPoint grid(Coordinate c) {
    return GridPoint.ofOnGrid(c);
  }
}
