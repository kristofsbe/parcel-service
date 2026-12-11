package be.kristofs.parcels.core.geometry;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.Polygon;

/** Properties of the overlap predicate and the overlap geometry. */
class OverlapPropertyTest {

  private static final GeometryRules RULES = CutPropertyTest.RULES;

  private enum Mode {
    RANDOM,
    EQUAL,
    CONTAINED,
    SHARED_EDGE,
    SHARED_VERTEX
  }

  /**
   * Symmetric; equal to the independent oracle {@code relate(a, b, "T********")} on millimetre
   * coordinates; equality and containment give true, a shared edge or a shared vertex only gives
   * false. When true, the overlap geometry is polygonal, on the grid and no larger than either
   * polygon; when false it has no area.
   */
  @ParameterizedTest(name = "seed {0}")
  @MethodSource("be.kristofs.parcels.core.geometry.PropertySupport#seeds")
  void overlap(long seed) {
    Map<String, Integer> seen = new TreeMap<>();
    for (int i = 0; i < PropertySupport.CASES_PER_SEED; i++) {
      Gen gen = new Gen(PropertySupport.caseRandom(seed, i));
      Mode mode = Mode.values()[gen.r.nextInt(Mode.values().length)];
      Polygon[] pair = pair(gen, mode);
      if (pair == null) {
        seen.merge("skipped-" + mode, 1, Integer::sum);
        continue;
      }
      Polygon a = pair[0];
      Polygon b = pair[1];
      PropertySupport.Case c =
          new PropertySupport.Case(seed, i).with("mode", mode).with("a", a).with("b", b);
      boolean ab = Overlap.interiorsIntersect(a, b);
      boolean ba = Overlap.interiorsIntersect(b, a);
      seen.merge(mode + "=" + ab, 1, Integer::sum);
      c.check(ab == ba, "symmetric");
      boolean oracle = mm(a).relate(mm(b), "T********");
      c.check(ab == oracle, () -> "matches relate T******** (" + oracle + ")");
      switch (mode) {
        case EQUAL, CONTAINED -> c.check(ab, "equality and containment overlap");
        case SHARED_EDGE, SHARED_VERTEX -> c.check(!ab, "touching only does not overlap");
        case RANDOM -> {}
      }
      Geometry g = Overlap.overlapGeometry(a, b);
      c.with("overlap", g);
      c.check(
          g.isEmpty()
              || g.getGeometryType().equals("Polygon")
              || g.getGeometryType().equals("MultiPolygon"),
          "polygonal");
      c.check(CanonicalGrid.isOnGrid(g), "overlap on the grid");
      if (ab) {
        // Snap rounding to 1 mm moves new vertices by at most sqrt(2)/2 mm, so the area can grow
        // by at most perimeter * 1 mm (visible on slivers).
        c.check(
            g.getArea() <= Math.min(a.getArea(), b.getArea()) + g.getLength() * 0.001,
            "no larger than either, up to the snap-rounding band");
      } else {
        c.check(g.getArea() == 0, "no overlap area when interiors are disjoint");
      }
    }
    System.out.println("overlap, seed " + seed + ": " + seen);
    for (Mode m : Mode.values()) {
      assertTrue(
          seen.keySet().stream().anyMatch(k -> k.startsWith(m + "=")),
          () -> "mode " + m + " not exercised: " + seen);
    }
  }

  private static Polygon @Nullable [] pair(Gen gen, Mode mode) {
    return switch (mode) {
      case RANDOM -> random(gen);
      case EQUAL -> equal(gen);
      case CONTAINED -> contained(gen);
      case SHARED_EDGE -> sharedEdge(gen);
      case SHARED_VERTEX -> sharedVertex(gen);
    };
  }

  private static Polygon[] random(Gen gen) {
    ValidPolygon a = gen.validPolygon(RULES);
    ValidPolygon b = gen.validPolygon(RULES);
    GridPoint ca = a.ring().get(0);
    GridPoint cb = b.ring().get(0);
    long dx = ca.x() - cb.x() + gen.between(-200_000L, 200_000L);
    long dy = ca.y() - cb.y() + gen.between(-200_000L, 200_000L);
    return new Polygon[] {a.polygon(), translated(b.ring(), dx, dy)};
  }

  private static Polygon[] equal(Gen gen) {
    Polygon a = gen.validPolygon(RULES).polygon();
    return new Polygon[] {a, (Polygon) a.copy()};
  }

  private static Polygon @Nullable [] contained(Gen gen) {
    ValidPolygon a = gen.validPolygon(RULES, Gen.Shape.CONVEX);
    long sx = 0;
    long sy = 0;
    for (GridPoint p : a.ring()) {
      sx += p.x();
      sy += p.y();
    }
    long cx = sx / a.ring().size();
    long cy = sy / a.ring().size();
    List<GridPoint> inner = new ArrayList<>();
    for (GridPoint p : a.ring()) {
      inner.add(new GridPoint((p.x() + cx) / 2, (p.y() + cy) / 2));
    }
    Polygon b = Gen.polygon(inner);
    if (!(PolygonValidator.validateRing(List.of(b.getCoordinates())) instanceof Validation.Valid)) {
      return null;
    }
    return gen.r.nextBoolean() ? new Polygon[] {a.polygon(), b} : new Polygon[] {b, a.polygon()};
  }

  private static Polygon @Nullable [] sharedEdge(Gen gen) {
    ValidPolygon base = gen.validPolygon(RULES);
    if (SplitPlanner.cut(base, gen.line(base), RULES) instanceof SplitOutcome.Split s) {
      return new Polygon[] {s.pieces().get(0).polygon(), s.pieces().get(1).polygon()};
    }
    return null;
  }

  private static Polygon @Nullable [] sharedVertex(Gen gen) {
    ValidPolygon a = gen.validPolygon(RULES, Gen.Shape.CONVEX);
    ValidPolygon b = gen.validPolygon(RULES, Gen.Shape.CONVEX);
    GridPoint right = unique(a.ring(), true);
    GridPoint left = unique(b.ring(), false);
    if (right == null || left == null) {
      return null;
    }
    return new Polygon[] {
      a.polygon(), translated(b.ring(), right.x() - left.x(), right.y() - left.y())
    };
  }

  /** The vertex with the largest (or smallest) x when it is the only one with that x. */
  private static @Nullable GridPoint unique(List<GridPoint> ring, boolean max) {
    GridPoint best = ring.get(0);
    for (GridPoint p : ring) {
      if (max ? p.x() > best.x() : p.x() < best.x()) {
        best = p;
      }
    }
    GridPoint chosen = best;
    long ties = ring.stream().filter(p -> p.x() == chosen.x()).count();
    return ties == 1 ? best : null;
  }

  private static Polygon translated(List<GridPoint> ring, long dx, long dy) {
    List<GridPoint> out = new ArrayList<>();
    for (GridPoint p : ring) {
      out.add(new GridPoint(p.x() + dx, p.y() + dy));
    }
    return Gen.polygon(out);
  }

  private static Polygon mm(Polygon p) {
    return Cutter.mmPolygon(Area.openRing(p.getExteriorRing()));
  }
}
