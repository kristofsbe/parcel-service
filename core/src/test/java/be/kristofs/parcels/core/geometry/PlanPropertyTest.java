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

/** Properties of split plans. */
class PlanPropertyTest {

  private static final GeometryRules RULES = CutPropertyTest.RULES;
  private static final GeometryRules NO_MINIMUM = new GeometryRules(0, 1000);

  /**
   * An accepted plan satisfies the split invariants ({@link SplitChecks}) and every line on its own
   * is a valid cut; {@code plan-line-invalid} names a line whose own cut gives that code; {@code
   * piece-below-minimum-area} only when the same plan without a minimum has such a piece; a
   * one-line plan gives the same pieces as the single cut.
   */
  @ParameterizedTest(name = "seed {0}")
  @MethodSource("be.kristofs.parcels.core.geometry.PropertySupport#seeds")
  void plan(long seed) {
    Map<String, Integer> outcomes = new TreeMap<>();
    for (int i = 0; i < PropertySupport.CASES_PER_SEED; i++) {
      Gen gen = new Gen(PropertySupport.caseRandom(seed, i));
      ValidPolygon parent = gen.validPolygon(RULES);
      List<LineString> lines = gen.plan(parent);
      PropertySupport.Case c =
          new PropertySupport.Case(seed, i).with("parent", parent.polygon()).with("lines", lines);
      SplitOutcome outcome = SplitPlanner.plan(parent, lines, RULES);
      switch (outcome) {
        case SplitOutcome.Split split -> {
          outcomes.merge("split", 1, Integer::sum);
          SplitChecks.check(c, parent, split, RULES);
          c.check(split.pieces().size() >= 2, "at least two pieces");
          for (LineString line : lines) {
            SplitOutcome alone = SplitPlanner.cut(parent, line, NO_MINIMUM);
            c.check(
                !(alone instanceof SplitOutcome.Rejected r) || !isLineCode(r.reason().code()),
                () -> "every line alone is a valid cut: " + alone);
          }
          if (lines.size() == 1) {
            c.check(
                split
                    .pieces()
                    .equals(
                        ((SplitOutcome.Split) SplitPlanner.cut(parent, lines.get(0), RULES))
                            .pieces()),
                "a one-line plan equals the cut");
          }
        }
        case SplitOutcome.Rejected rejected -> {
          SplitReason reason = rejected.reason();
          outcomes.merge(reason.code(), 1, Integer::sum);
          c.with("reason", reason);
          if (reason.code().equals(SplitReason.PLAN_LINE_INVALID)) {
            Integer index = reason.lineIndex();
            int line = index == null ? 0 : index;
            c.check(index != null && reason.lineReason() != null, "lineIndex and lineReason set");
            SplitOutcome alone = SplitPlanner.cut(parent, lines.get(line), RULES);
            c.check(
                alone instanceof SplitOutcome.Rejected r
                    && r.reason().code().equals(reason.lineReason()),
                () -> "the line alone gives " + reason.lineReason() + ": " + alone);
          } else if (reason.code().equals(SplitReason.PIECE_BELOW_MINIMUM_AREA)) {
            SplitOutcome free = SplitPlanner.plan(parent, lines, NO_MINIMUM);
            c.check(
                free instanceof SplitOutcome.Split s
                    && s.pieces().stream()
                        .anyMatch(p -> p.twiceAreaMm2() < RULES.minTwiceAreaMm2()),
                () -> "without a minimum some piece is below it: " + free);
          }
        }
      }
    }
    System.out.println("split plan, seed " + seed + ": " + outcomes);
    assertTrue(
        outcomes.getOrDefault("split", 0) >= PropertySupport.CASES_PER_SEED / 10,
        () -> "too few accepted plans: " + outcomes);
  }

  /**
   * Rectilinear parents cut by axis-parallel lines at grid coordinates have every intersection on
   * the grid, so nothing is rounded. Then the plan equals applying the lines one after the other to
   * the pieces (compared as sets of canonical rings). With slanted lines this is not guaranteed: a
   * crossing snapped in the plan differs from the point where a later line meets an already snapped
   * cut.
   */
  @ParameterizedTest(name = "seed {0}")
  @MethodSource("be.kristofs.parcels.core.geometry.PropertySupport#seeds")
  void planEqualsSequentialCutsWithoutRounding(long seed) {
    int compared = 0;
    for (int i = 0; i < PropertySupport.CASES_PER_SEED; i++) {
      Gen gen = new Gen(PropertySupport.caseRandom(seed, i));
      ValidPolygon parent = gen.validRectilinear(NO_MINIMUM);
      List<LineString> lines = gen.axisPlan(parent);
      PropertySupport.Case c =
          new PropertySupport.Case(seed, i).with("parent", parent.polygon()).with("lines", lines);
      if (!(SplitPlanner.plan(parent, lines, NO_MINIMUM) instanceof SplitOutcome.Split split)) {
        continue;
      }
      List<ValidPolygon> pieces = new ArrayList<>(List.of(parent));
      boolean defined = true;
      for (LineString line : lines) {
        List<ValidPolygon> next = new ArrayList<>();
        for (ValidPolygon piece : pieces) {
          switch (SplitPlanner.cut(piece, line, NO_MINIMUM)) {
            case SplitOutcome.Split s -> next.addAll(s.pieces());
            case SplitOutcome.Rejected r -> {
              String code = r.reason().code();
              if (code.equals(SplitReason.CUT_MISSES_PARCEL)
                  || code.equals(SplitReason.CUT_ALONG_EDGE)) {
                next.add(piece);
              } else {
                defined = false;
                next.add(piece);
              }
            }
          }
        }
        pieces = next;
      }
      if (!defined) {
        continue;
      }
      compared++;
      Set<ValidPolygon> sequential = new HashSet<>(pieces);
      Set<ValidPolygon> together = new HashSet<>(split.pieces());
      c.with("plan pieces", split.pieces().stream().map(ValidPolygon::polygon).toList());
      c.with("sequential pieces", pieces.stream().map(ValidPolygon::polygon).toList());
      c.check(sequential.equals(together), "plan equals sequential cuts");
    }
    int n = compared;
    assertTrue(n >= PropertySupport.CASES_PER_SEED / 4, () -> "too few compared: " + n);
  }

  static boolean isLineCode(String code) {
    return Set.of(
            SplitReason.NON_INTEGER_COORDINATE,
            SplitReason.CUT_POINT_COUNT,
            SplitReason.OUT_OF_EXTENT,
            SplitReason.CUT_DEGENERATE_LINE,
            SplitReason.CUT_SELF_INTERSECTS,
            SplitReason.CUT_ENDPOINT_INSIDE,
            SplitReason.CUT_ALONG_EDGE,
            SplitReason.CUT_MISSES_PARCEL,
            SplitReason.CUT_MORE_THAN_TWO_PIECES,
            SplitReason.CUT_REENTERS_PARCEL)
        .contains(code);
  }
}
