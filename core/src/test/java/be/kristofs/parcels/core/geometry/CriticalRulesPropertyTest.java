package be.kristofs.parcels.core.geometry;

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;

/**
 * Boundary cases of the rules on the critical-mutant list (build/mutation/mutation-thresholds.json,
 * ADR-013): rounding below zero, area exactly at the minimum, a cut whose entry and exit snap to
 * the same grid point, and the overlap test on positions off the grid.
 */
class CriticalRulesPropertyTest {

  private static final int CASES = 500;

  /** Rounding is floor(num / den + 1/2) for every sign, not only for positions in the extent. */
  @ParameterizedTest(name = "seed {0}")
  @MethodSource("be.kristofs.parcels.core.geometry.PropertySupport#seeds")
  void roundHalfUpIsFloorOfValuePlusHalf(long seed) {
    for (int i = 0; i < CASES; i++) {
      Gen gen = new Gen(PropertySupport.caseRandom(seed, i));
      long den = gen.between(1L, 2_000L);
      // Every third case is an exact tie: num / den = k + 1/2.
      long num =
          i % 3 == 0 && den % 2 == 0
              ? gen.between(-1_000L, 1_000L) * den + den / 2
              : gen.between(-2_000_000L, 2_000_000L);
      long expected = Math.floorDiv(2 * num + den, 2 * den);
      long got = Exact.roundHalfUp(BigInteger.valueOf(num), BigInteger.valueOf(den));
      new PropertySupport.Case(seed, i)
          .with("num", num)
          .with("den", den)
          .with("got", got)
          .check(got == expected, "roundHalfUp(num, den) == floor(num / den + 1/2) = " + expected);
    }
  }

  /** A parcel of exactly the minimum area is valid; one square millimetre less is not. */
  @ParameterizedTest(name = "seed {0}")
  @MethodSource("be.kristofs.parcels.core.geometry.PropertySupport#seeds")
  void parcelAtExactlyMinimumAreaIsValid(long seed) {
    for (int i = 0; i < CASES; i++) {
      Gen gen = new Gen(PropertySupport.caseRandom(seed, i));
      long[] wh = sidesWithArea(gen);
      GeometryRules rules = rulesFor(wh[0] * wh[1]);
      GridPoint o = gen.centre();
      Polygon exact = rectangle(o, wh[0], wh[1]);
      Polygon less = notchedOneMm2Less(o, wh[0], wh[1]);
      PropertySupport.Case c =
          new PropertySupport.Case(seed, i)
              .with("minAreaM2", rules.minAreaM2())
              .with("exact", exact)
              .with("less", less);
      c.check(
          PolygonValidator.validate(exact, rules) instanceof Validation.Valid,
          "area == minimum is valid");
      c.check(
          code(PolygonValidator.validate(less, rules)).equals(GeometryReason.BELOW_MINIMUM_AREA),
          "area == minimum - 1 mm² is below-minimum-area");
    }
  }

  /** A cut into two pieces of exactly the minimum area succeeds; 1 mm off-centre it is refused. */
  @ParameterizedTest(name = "seed {0}")
  @MethodSource("be.kristofs.parcels.core.geometry.PropertySupport#seeds")
  void piecesAtExactlyMinimumAreaAreAccepted(long seed) {
    for (int i = 0; i < CASES; i++) {
      Gen gen = new Gen(PropertySupport.caseRandom(seed, i));
      long[] wh = sidesWithArea(gen);
      long w = wh[0];
      long h = wh[1];
      GeometryRules rules = rulesFor(w * h);
      GridPoint o = gen.centre();
      Polygon parent = rectangle(o, 2 * w, h);
      LineString middle = vertical(o.x() + w, o.y(), h);
      LineString offCentre = vertical(o.x() + w - 1, o.y(), h);
      PropertySupport.Case c =
          new PropertySupport.Case(seed, i)
              .with("minAreaM2", rules.minAreaM2())
              .with("parent", parent)
              .with("middle", middle)
              .with("offCentre", offCentre);
      ValidPolygon vp = valid(parent, rules, c);
      SplitOutcome split = SplitPlanner.cut(vp, middle, rules);
      c.check(
          split instanceof SplitOutcome.Split s && s.pieces().size() == 2,
          () -> "two pieces of exactly the minimum area: " + split);
      SplitOutcome refused = SplitPlanner.cut(vp, offCentre, rules);
      c.check(
          code(refused).equals(SplitReason.PIECE_BELOW_MINIMUM_AREA),
          () -> "a piece 1 mm narrower is below the minimum: " + refused);
    }
  }

  /**
   * A line a*x + b*y = 1 through integer points just past a corner enters and leaves the parcel
   * less than half a millimetre from the corner, so both points snap onto the corner: after
   * snapping the cut gives one piece, which is {@code cut-snap-invalid}, not a split.
   */
  @ParameterizedTest(name = "seed {0}")
  @MethodSource("be.kristofs.parcels.core.geometry.PropertySupport#seeds")
  void cornerCutSnappingToOnePointIsRefused(long seed) {
    // {a, b, x and y of a point with x < 0, of a point with y < 0}; a, b >= 3 keep both crossings
    // (1/a, 0) and (0, 1/b) within half a millimetre of the corner.
    long[][] lines = {
      {3, 4, -1, 1, 3, -2}, {4, 3, -2, 3, 1, -1}, {3, 5, -3, 2, 2, -1}, {5, 3, -1, 2, 2, -3}
    };
    GeometryRules rules = CutPropertyTest.RULES;
    for (int i = 0; i < CASES; i++) {
      Gen gen = new Gen(PropertySupport.caseRandom(seed, i));
      long[] l = lines[gen.r.nextInt(lines.length)];
      GridPoint o = gen.centre();
      Polygon parent = rectangle(o, gen.between(1_000L, 50_000L), gen.between(1_000L, 50_000L));
      long t = gen.between(0L, 20L);
      long s = gen.between(0L, 20L);
      // Direction along the line: (b, -a).
      LineString line =
          Gen.line(
              new GridPoint(o.x() + l[2] - t * l[1], o.y() + l[3] + t * l[0]),
              new GridPoint(o.x() + l[4] + s * l[1], o.y() + l[5] - s * l[0]));
      PropertySupport.Case c =
          new PropertySupport.Case(seed, i).with("parent", parent).with("line", line);
      SplitOutcome outcome = SplitPlanner.cut(valid(parent, rules, c), line, rules);
      c.check(
          code(outcome).equals(SplitReason.CUT_SNAP_INVALID),
          () -> "one piece after snapping is cut-snap-invalid: " + outcome);
    }
  }

  /**
   * Off the grid the overlap test runs in metres. One polygon on the grid, one off it, overlapping
   * by 0.4 mm: they overlap, although on the millimetre grid they would only touch. Sharing an edge
   * exactly, or a gap of 0.4 mm, is no overlap.
   */
  @ParameterizedTest(name = "seed {0}")
  @MethodSource("be.kristofs.parcels.core.geometry.PropertySupport#seeds")
  void overlapOffTheGridUsesMetres(long seed) {
    for (int i = 0; i < CASES; i++) {
      Gen gen = new Gen(PropertySupport.caseRandom(seed, i));
      GridPoint o = gen.centre();
      GridPoint top =
          new GridPoint(o.x() + gen.between(1_000L, 50_000L), o.y() + gen.between(1_000L, 50_000L));
      double x0 = o.xMetres();
      double y0 = o.yMetres();
      double edge = top.xMetres();
      double w = edge - x0;
      double h = top.yMetres() - y0;
      Polygon onGrid = metres(x0, y0, edge, top.yMetres());
      Polygon overlapping = metres(edge - 0.0004, y0, edge + w, y0 + h);
      Polygon sharing = metres(edge, y0 + 0.0003, edge + w, y0 + h + 0.0003);
      Polygon apart = metres(edge + 0.0004, y0, edge + w, y0 + h);
      PropertySupport.Case c =
          new PropertySupport.Case(seed, i)
              .with("onGrid", onGrid)
              .with("overlapping", overlapping)
              .with("sharing", sharing)
              .with("apart", apart);
      c.check(
          CanonicalGrid.isOnGrid(onGrid) && !CanonicalGrid.isOnGrid(overlapping),
          "test setup: one polygon on the grid, one off it");
      c.check(Overlap.interiorsIntersect(onGrid, overlapping), "0.4 mm overlap (a, b)");
      c.check(Overlap.interiorsIntersect(overlapping, onGrid), "0.4 mm overlap (b, a)");
      c.check(!Overlap.interiorsIntersect(onGrid, sharing), "shared edge (a, b)");
      c.check(!Overlap.interiorsIntersect(sharing, onGrid), "shared edge (b, a)");
      c.check(!Overlap.interiorsIntersect(onGrid, apart), "0.4 mm apart (a, b)");
      c.check(!Overlap.interiorsIntersect(apart, onGrid), "0.4 mm apart (b, a)");
    }
  }

  // ---- helpers -------------------------------------------------------------------------------

  /** Sides w, h in mm whose product is a whole number of square centimetres (100 mm²). */
  private static long[] sidesWithArea(Gen gen) {
    long w = 10 * gen.between(10L, 3_000L);
    long h = 10 * gen.between(10L, 3_000L);
    return new long[] {w, h};
  }

  /** Rules whose minimum is exactly the given area in mm² (a whole number of cm²). */
  private static GeometryRules rulesFor(long areaMm2) {
    GeometryRules rules = new GeometryRules(areaMm2 / 1_000_000.0, 1000);
    if (rules.minTwiceAreaMm2() != 2 * areaMm2) {
      throw new IllegalStateException("minimum area not exact: " + areaMm2);
    }
    return rules;
  }

  private static Polygon rectangle(GridPoint o, long w, long h) {
    return Gen.polygon(
        List.of(
            o,
            new GridPoint(o.x() + w, o.y()),
            new GridPoint(o.x() + w, o.y() + h),
            new GridPoint(o.x(), o.y() + h)));
  }

  /** The w x h rectangle with a 1 mm x 1 mm notch at the top-right corner: 1 mm² less. */
  private static Polygon notchedOneMm2Less(GridPoint o, long w, long h) {
    return Gen.polygon(
        List.of(
            o,
            new GridPoint(o.x() + w, o.y()),
            new GridPoint(o.x() + w, o.y() + h - 1),
            new GridPoint(o.x() + w - 1, o.y() + h - 1),
            new GridPoint(o.x() + w - 1, o.y() + h),
            new GridPoint(o.x(), o.y() + h)));
  }

  private static LineString vertical(long x, long y0, long h) {
    return Gen.line(new GridPoint(x, y0 - 1_000), new GridPoint(x, y0 + h + 1_000));
  }

  private static Polygon metres(double x0, double y0, double x1, double y1) {
    return CanonicalGrid.FACTORY.createPolygon(
        new Coordinate[] {
          new Coordinate(x0, y0),
          new Coordinate(x1, y0),
          new Coordinate(x1, y1),
          new Coordinate(x0, y1),
          new Coordinate(x0, y0)
        });
  }

  private static ValidPolygon valid(Polygon p, GeometryRules rules, PropertySupport.Case c) {
    Validation v = PolygonValidator.validate(p, rules);
    c.check(v instanceof Validation.Valid, () -> "test setup: parent valid: " + v);
    return ((Validation.Valid) v).polygon();
  }

  private static String code(Validation v) {
    return v instanceof Validation.Invalid inv ? inv.reasons().get(0).code() : "valid";
  }

  private static String code(SplitOutcome o) {
    return o instanceof SplitOutcome.Rejected r ? r.reasons().get(0).code() : "split";
  }
}
