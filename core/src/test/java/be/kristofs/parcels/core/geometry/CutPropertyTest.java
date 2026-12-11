package be.kristofs.parcels.core.geometry;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.operation.polygonize.Polygonizer;

/** Properties of a single cut. */
class CutPropertyTest {

  /** Small minimum so thin parents and slivers are exercised. */
  static final GeometryRules RULES = new GeometryRules(0.01, 1000);

  private static final GeometryFactory MM = new GeometryFactory(new PrecisionModel(), 0);

  private static final Set<String> CUT_CODES =
      Set.of(
          SplitReason.CUT_DEGENERATE_LINE,
          SplitReason.CUT_ENDPOINT_INSIDE,
          SplitReason.CUT_ALONG_EDGE,
          SplitReason.CUT_MISSES_PARCEL,
          SplitReason.CUT_MORE_THAN_TWO_PIECES,
          SplitReason.CUT_SNAP_INVALID,
          SplitReason.PIECE_BELOW_MINIMUM_AREA);

  /**
   * An accepted cut gives exactly two pieces with the split invariants ({@link SplitChecks}). The
   * line classification agrees with an independent JTS oracle (polygonize the boundary noded with
   * the unsnapped line and count the faces inside the parent): one face means {@code
   * cut-misses-parcel}, three or more {@code cut-more-than-two-pieces}, two means accepted or
   * refused only after snapping ({@code cut-snap-invalid}, {@code piece-below-minimum-area}).
   */
  @ParameterizedTest(name = "seed {0}")
  @MethodSource("be.kristofs.parcels.core.geometry.PropertySupport#seeds")
  void singleCut(long seed) {
    Map<String, Integer> outcomes = new TreeMap<>();
    for (int i = 0; i < PropertySupport.CASES_PER_SEED; i++) {
      Gen gen = new Gen(PropertySupport.caseRandom(seed, i));
      ValidPolygon parent = gen.validPolygon(RULES);
      LineString line = gen.line(parent);
      PropertySupport.Case c =
          new PropertySupport.Case(seed, i).with("parent", parent.polygon()).with("line", line);
      SplitOutcome outcome = SplitPlanner.cut(parent, line, RULES);
      switch (outcome) {
        case SplitOutcome.Split split -> {
          outcomes.merge("split", 1, Integer::sum);
          c.check(split.pieces().size() == 2, "exactly two pieces");
          c.check(split.neighbours().isEmpty(), "no neighbours");
          SplitChecks.check(c, parent, split, RULES);
          checkOracle(c, parent, line, 2);
        }
        case SplitOutcome.Rejected rejected -> {
          String code = rejected.reason().code();
          outcomes.merge(code, 1, Integer::sum);
          c.with("reason", rejected.reason());
          c.check(CUT_CODES.contains(code), "a cut code");
          switch (code) {
            case SplitReason.CUT_MISSES_PARCEL -> checkOracle(c, parent, line, 1);
            case SplitReason.CUT_MORE_THAN_TWO_PIECES -> checkOracle(c, parent, line, 3);
            case SplitReason.CUT_SNAP_INVALID, SplitReason.PIECE_BELOW_MINIMUM_AREA ->
                checkOracle(c, parent, line, 2);
            default -> {}
          }
        }
      }
    }
    System.out.println("single cut, seed " + seed + ": " + outcomes);
    int splits = outcomes.getOrDefault("split", 0);
    assertTrue(splits >= PropertySupport.CASES_PER_SEED / 4, () -> "too few splits: " + outcomes);
    assertTrue(
        outcomes.getOrDefault(SplitReason.CUT_MORE_THAN_TWO_PIECES, 0) > 0
            && outcomes.getOrDefault(SplitReason.CUT_MISSES_PARCEL, 0) > 0,
        () -> "refusals not exercised: " + outcomes);
  }

  /** expected: 1 (misses), 2 (two pieces), 3 (three or more). */
  private static void checkOracle(
      PropertySupport.Case c, ValidPolygon parent, LineString line, int expected) {
    int faces = oracleFaces(parent, line);
    c.check(
        Math.min(faces, 3) == expected,
        () -> "JTS oracle counts " + faces + " faces, expected class " + expected);
  }

  /** Faces inside the parent of the boundary noded with the line, in mm (JTS, unsnapped). */
  static int oracleFaces(ValidPolygon parent, LineString line) {
    Polygon p = Cutter.mmPolygon(parent.ring());
    Coordinate[] cs = line.getCoordinates();
    LineString l =
        MM.createLineString(
            new Coordinate[] {
              new Coordinate(Math.round(cs[0].x * 1000), Math.round(cs[0].y * 1000)),
              new Coordinate(Math.round(cs[1].x * 1000), Math.round(cs[1].y * 1000))
            });
    Geometry noded = p.getExteriorRing().union(l);
    Polygonizer polygonizer = new Polygonizer();
    polygonizer.add(noded);
    Geometry faces = polygonizer.getGeometry();
    int count = 0;
    for (int i = 0; i < faces.getNumGeometries(); i++) {
      if (p.contains(faces.getGeometryN(i).getInteriorPoint())) {
        count++;
      }
    }
    return count;
  }
}
