package be.kristofs.parcels.core.geometry;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;

/**
 * The shared-edge rule: a split next to neighbours keeps every ring valid, no two interiors
 * intersecting, and edges that get a snapped vertex identical in the piece and the neighbour.
 */
class NeighbourPropertyTest {

  private static final GeometryRules RULES = CutPropertyTest.RULES;

  /**
   * Two configurations: (a) the neighbour is the other piece of an earlier cut (fully shared edge,
   * vertex-matched); (b) the parent is convex and the neighbour is a quadrilateral on part of one
   * parent edge's line (shorter, longer, or overlapping the edge: T-junctions). After {@code
   * splitInSet}: the active set (pieces + neighbours) has no problem, every neighbour is valid, and
   * every piece edge with a snapped vertex that overlaps a neighbour edge over a positive length is
   * identical to it.
   */
  @ParameterizedTest(name = "seed {0}")
  @MethodSource("be.kristofs.parcels.core.geometry.PropertySupport#seeds")
  void sharedEdgesStayExact(long seed) {
    Map<String, Integer> outcomes = new TreeMap<>();
    int changedNeighbours = 0;
    for (int i = 0; i < PropertySupport.CASES_PER_SEED; i++) {
      Gen gen = new Gen(PropertySupport.caseRandom(seed, i));
      List<SetMember> members = gen.r.nextBoolean() ? fromEarlierCut(gen) : tJunction(gen);
      if (members.isEmpty()) {
        outcomes.merge("no-configuration", 1, Integer::sum);
        continue;
      }
      ValidPolygon target =
          ((Validation.Valid) PolygonValidator.validate(members.get(0).polygon(), RULES)).polygon();
      List<LineString> lines = gen.r.nextInt(3) == 0 ? gen.plan(target) : List.of(gen.line(target));
      PropertySupport.Case c = new PropertySupport.Case(seed, i).with("lines", lines);
      members.forEach(m -> c.with("member " + m.id(), m.polygon()));
      SplitOutcome outcome = SplitPlanner.splitInSet(members, "a", lines, RULES);
      if (!(outcome instanceof SplitOutcome.Split split)) {
        outcomes.merge(((SplitOutcome.Rejected) outcome).reason().code(), 1, Integer::sum);
        continue;
      }
      outcomes.merge("split", 1, Integer::sum);
      SplitChecks.check(c, target, split, RULES);
      List<Polygon> all = new ArrayList<>();
      split.pieces().forEach(p -> all.add(p.polygon()));
      for (SplitOutcome.NeighbourUpdate n : split.neighbours()) {
        all.add(n.polygon());
        c.with("neighbour after", n.polygon());
        if (n.changed()) {
          changedNeighbours++;
        }
      }
      c.check(
          ActiveSet.check(all, new GeometryRules(0, 1000)).isEmpty(),
          () -> "active set has no problem: " + ActiveSet.check(all, new GeometryRules(0, 1000)));
      Set<GridPoint> inserted = new HashSet<>();
      split.inserted().forEach(p -> inserted.add(GridPoint.ofOnGrid(p)));
      for (ValidPolygon piece : split.pieces()) {
        List<GridPoint> pr = piece.ring();
        for (SplitOutcome.NeighbourUpdate n : split.neighbours()) {
          List<GridPoint> nr = Area.openRing(n.polygon().getExteriorRing());
          for (int a = 0; a < pr.size(); a++) {
            GridPoint p = pr.get(a);
            GridPoint q = pr.get((a + 1) % pr.size());
            if (!inserted.contains(p) && !inserted.contains(q)) {
              continue;
            }
            for (int b = 0; b < nr.size(); b++) {
              GridPoint r = nr.get(b);
              GridPoint s = nr.get((b + 1) % nr.size());
              if (Exact.collinearOverlap(p, q, r, s)) {
                boolean same = (p.equals(r) && q.equals(s)) || (p.equals(s) && q.equals(r));
                c.check(same, () -> "shared edge identical: " + p + "-" + q + " vs " + r + "-" + s);
              }
            }
          }
        }
      }
    }
    System.out.println(
        "neighbours, seed " + seed + ": " + outcomes + ", changed " + changedNeighbours);
    int changed = changedNeighbours;
    assertTrue(
        outcomes.getOrDefault("split", 0) >= PropertySupport.CASES_PER_SEED / 5 && changed > 0,
        () -> "not meaningful: " + outcomes + ", changed neighbours " + changed);
  }

  /** Target a and neighbour b are the two pieces of a valid cut of a random polygon. */
  private static List<SetMember> fromEarlierCut(Gen gen) {
    ValidPolygon base = gen.validPolygon(RULES);
    for (int attempt = 0; attempt < 20; attempt++) {
      if (SplitPlanner.cut(base, gen.line(base), RULES) instanceof SplitOutcome.Split s) {
        int k = gen.r.nextInt(2);
        return List.of(
            new SetMember("a", s.pieces().get(k).polygon()),
            new SetMember("b", s.pieces().get(1 - k).polygon()));
      }
    }
    return List.of();
  }

  /**
   * A convex target and a quadrilateral neighbour outside one of its edges, with its inner edge on
   * that edge's line from U to V: points P + k * step with an integer step along the edge.
   */
  private static List<SetMember> tJunction(Gen gen) {
    ValidPolygon target =
        gen.validPolygon(RULES, gen.r.nextBoolean() ? Gen.Shape.CONVEX : Gen.Shape.RECTANGLE);
    List<GridPoint> ring = target.ring();
    int n = ring.size();
    int e = gen.r.nextInt(n);
    GridPoint p = ring.get(e);
    GridPoint q = ring.get((e + 1) % n);
    long dx = q.x() - p.x();
    long dy = q.y() - p.y();
    long g = gcd(Math.abs(dx), Math.abs(dy));
    long sx = dx / g;
    long sy = dy / g;
    // Grid steps along the edge line; the edge itself is g steps long.
    long ku = gen.between(-g / 2, g - 1);
    long kv = gen.between(Math.max(ku + 1, 1), g + g / 2 + 1);
    GridPoint u = new GridPoint(p.x() + ku * sx, p.y() + ku * sy);
    GridPoint v = new GridPoint(p.x() + kv * sx, p.y() + kv * sy);
    // Outward: the target is counter-clockwise, so the outside of p->q is on the right.
    double len = Math.hypot((double) dx, (double) dy);
    long depth = gen.between(1_000L, 50_000L);
    long ox = Math.round(dy / len * depth);
    long oy = Math.round(-dx / len * depth);
    List<GridPoint> nb =
        List.of(u, new GridPoint(u.x() + ox, u.y() + oy), new GridPoint(v.x() + ox, v.y() + oy), v);
    Polygon neighbour = Gen.polygon(nb);
    if (!(PolygonValidator.validate(neighbour, RULES) instanceof Validation.Valid)
        || Overlap.interiorsIntersect(neighbour, target.polygon())) {
      return List.of();
    }
    return List.of(new SetMember("a", target.polygon()), new SetMember("b", neighbour));
  }

  private static long gcd(long a, long b) {
    return b == 0 ? Math.max(a, 1) : gcd(b, a % b);
  }
}
