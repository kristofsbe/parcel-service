package be.kristofs.parcels.core.geometry;

import static be.kristofs.parcels.core.geometry.MiniJson.arr;
import static be.kristofs.parcels.core.geometry.MiniJson.obj;
import static be.kristofs.parcels.core.geometry.MiniJson.opt;
import static be.kristofs.parcels.core.geometry.MiniJson.req;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.operation.valid.IsValidOp;

/**
 * Runs every case of parcel-editor's pinned fixture release (and {@code fixtures/extra}) through
 * core: ok/reason (+ lineIndex, lineReason), piece count, sorted piece areas, parent area, inserted
 * points, neighbours (vertex count, area, contained points), canonical rings where given, and the
 * {@code jtsValid} flag against plain JTS. For ok cases the rings are also compared with
 * parcel-geom's {@code results.json} (the differential check), and the conservation rules are
 * checked. Divide and round-trip cases are skipped (listed as skipped).
 */
class FixtureCorpusTest {

  private static final Path ROOT = Path.of(System.getProperty("fixtures.dir", "../fixtures"));
  private static final Path RELEASE = ROOT.resolve("parcel-editor/v0.2.0");
  private static final Path CASES = RELEASE.resolve("fixtures");
  private static final Path EXTRA = ROOT.resolve("extra");

  /** Cases of the pinned release that contradict an announced rule (none for 0.2.0). */
  private static final Map<String, String> ERRATA = Map.of();

  /** Per file: passed, failed, skipped. */
  private static final Map<String, AtomicIntegerArray> COUNTS =
      Collections.synchronizedMap(new TreeMap<>());

  private static final GeometryFactory MM_FACTORY = new GeometryFactory(new PrecisionModel(), 0);

  private static final Map<String, Object> RESULTS = obj(read(RELEASE.resolve("results.json")));

  @TestFactory
  Stream<DynamicTest> validate() {
    return cases(CASES, "validate.json", true, this::runValidate);
  }

  @TestFactory
  Stream<DynamicTest> cut() {
    return cases(CASES, "cut.json", true, this::runCut);
  }

  @TestFactory
  Stream<DynamicTest> splitPlan() {
    return cases(CASES, "split-plan.json", true, this::runPlan);
  }

  @TestFactory
  Stream<DynamicTest> neighbourCut() {
    return cases(CASES, "neighbour-cut.json", true, this::runNeighbourCut);
  }

  @TestFactory
  Stream<DynamicTest> divide() {
    return cases(
        CASES,
        "divide.json",
        false,
        (category, c, result) ->
            Assumptions.abort("divide-by-area is not implemented in core (no API endpoint)"));
  }

  @TestFactory
  Stream<DynamicTest> roundtrip() {
    return cases(
        CASES,
        "roundtrip.json",
        false,
        (category, c, result) ->
            Assumptions.abort("WGS84 round trip belongs to the API edge (proj4j), not core"));
  }

  @TestFactory
  Stream<DynamicTest> extraValidate() {
    return cases(EXTRA, "validate.json", false, this::runValidate);
  }

  @TestFactory
  Stream<DynamicTest> extraCut() {
    return cases(EXTRA, "cut.json", false, this::runCut);
  }

  @TestFactory
  Stream<DynamicTest> extraSplitPlan() {
    return cases(EXTRA, "split-plan.json", false, this::runPlan);
  }

  @TestFactory
  Stream<DynamicTest> extraSnap() {
    return cases(EXTRA, "snap.json", false, this::runSnap);
  }

  @AfterAll
  static void printCounts() {
    StringBuilder sb = new StringBuilder("fixture corpus (passed / failed / skipped):\n");
    COUNTS.forEach((file, n) ->
        sb.append(String.format("  %-36s %3d / %d / %d%n", file, n.get(0), n.get(1), n.get(2))));
    System.out.print(sb);
  }

  // ---- runner -----------------------------------------------------------------------------

  @FunctionalInterface
  private interface CaseRunner {
    void run(String category, Map<String, Object> c, @Nullable Map<String, Object> result);
  }

  private Stream<DynamicTest> cases(Path dir, String file, boolean withResults, CaseRunner runner) {
    Map<String, Object> doc = obj(read(dir.resolve(file)));
    String category = (String) req(doc, "category");
    String label = dir.getFileName() + "/" + file;
    AtomicIntegerArray counts = COUNTS.computeIfAbsent(label, k -> new AtomicIntegerArray(3));
    List<DynamicTest> tests = new ArrayList<>();
    for (Object o : arr(req(doc, "cases"))) {
      Map<String, Object> c = obj(o);
      String id = (String) req(c, "id");
      Map<String, Object> result = withResults ? result(category, id) : null;
      tests.add(
          DynamicTest.dynamicTest(
              label + " " + id,
              () -> {
                String erratum = withResults ? ERRATA.get(category + "/" + id) : null;
                try {
                  if (erratum != null) {
                    Assumptions.abort(erratum);
                  }
                  runner.run(category, c, result);
                  counts.incrementAndGet(0);
                } catch (org.opentest4j.TestAbortedException skipped) {
                  counts.incrementAndGet(2);
                  throw skipped;
                } catch (Throwable failure) {
                  counts.incrementAndGet(1);
                  throw failure;
                }
              }));
    }
    return tests.stream();
  }

  private static @Nullable Map<String, Object> result(String category, String id) {
    for (Object o : arr(req(obj(req(RESULTS, "results")), category))) {
      if (id.equals(req(obj(o), "id"))) {
        return obj(o);
      }
    }
    return null;
  }

  // ---- validate ---------------------------------------------------------------------------

  private void runValidate(
      String category, Map<String, Object> c, @Nullable Map<String, Object> r) {
    Map<String, Object> input = obj(req(c, "input"));
    Map<String, Object> expected = obj(req(c, "expected"));
    List<Coordinate> ring = metres(arr(req(input, "ring")));
    Validation v = PolygonValidator.validateRing(ring);
    if ((Boolean) req(expected, "ok")) {
      Validation.Valid valid = assertValid(v);
      ValidPolygon p = valid.polygon();
      assertEquals(
          Long.parseLong((String) req(expected, "area2Mm2")), p.twiceAreaMm2(), "area2Mm2");
      assertEquals(num(req(expected, "vertexCount")), p.positionCount(), "vertexCount");
      Object expectedRing = opt(expected, "ring");
      if (expectedRing != null) {
        assertEquals(mmPoints(arr(expectedRing)), closedMm(p), "canonical ring");
      }
      assertEquals(
          Validation.Valid.class,
          PolygonValidator.validateRing(p.positions()).getClass(),
          "valid again");
    } else {
      assertReason(v, (String) req(expected, "reason"));
    }
    Object jts = opt(expected, "jtsValid");
    if (jts != null) {
      assertEquals(jts, jtsValidMm(arr(req(input, "ring"))), "jtsValid (JTS IsValidOp on mm)");
    }
  }

  // ---- cut, plan, neighbours ----------------------------------------------------------------

  private void runCut(String category, Map<String, Object> c, @Nullable Map<String, Object> r) {
    Map<String, Object> input = obj(req(c, "input"));
    ValidPolygon parent = parent(arr(req(input, "ring")));
    SplitOutcome outcome = SplitPlanner.cut(parent, line(arr(req(input, "line"))), rules(input));
    assertSplit(parent, outcome, obj(req(c, "expected")), r);
  }

  private void runPlan(String category, Map<String, Object> c, @Nullable Map<String, Object> r) {
    Map<String, Object> input = obj(req(c, "input"));
    ValidPolygon parent = parent(arr(req(input, "ring")));
    List<LineString> lines = new ArrayList<>();
    for (Object l : arr(req(input, "lines"))) {
      lines.add(line(arr(l)));
    }
    SplitOutcome outcome = SplitPlanner.plan(parent, lines, rules(input));
    assertSplit(parent, outcome, obj(req(c, "expected")), r);
  }

  private void runNeighbourCut(
      String category, Map<String, Object> c, @Nullable Map<String, Object> r) {
    Map<String, Object> input = obj(req(c, "input"));
    List<SetMember> members = new ArrayList<>();
    ValidPolygon target = null;
    for (Object o : arr(req(input, "parcels"))) {
      Map<String, Object> p = obj(o);
      List<Coordinate> ring = metres(arr(req(p, "ring")));
      members.add(new SetMember((String) req(p, "id"), polygon(ring)));
      if (req(p, "id").equals(req(input, "targetId"))) {
        target = parent(arr(req(p, "ring")));
      }
    }
    List<LineString> lines = new ArrayList<>();
    for (Object l : arr(req(input, "lines"))) {
      lines.add(line(arr(l)));
    }
    SplitOutcome outcome =
        SplitPlanner.splitInSet(members, (String) req(input, "targetId"), lines, rules(input));
    Map<String, Object> expected = obj(req(c, "expected"));
    if (target == null) {
      assertReason(outcome, (String) req(expected, "reason"));
      return;
    }
    assertSplit(target, outcome, expected, r);
    if (!(Boolean) req(expected, "ok")) {
      return;
    }
    SplitOutcome.Split split = (SplitOutcome.Split) outcome;
    List<Map<String, Object>> expectedNeighbours = new ArrayList<>();
    for (Object o : arr(req(expected, "neighbours"))) {
      expectedNeighbours.add(obj(o));
    }
    for (Map<String, Object> en : expectedNeighbours) {
      SplitOutcome.NeighbourUpdate actual =
          split.neighbours().stream()
              .filter(nu -> nu.id().equals(req(en, "id")))
              .findFirst()
              .orElseThrow(() -> new AssertionError("neighbour " + req(en, "id") + " missing"));
      List<List<Long>> ring = openMm(actual.polygon());
      assertEquals(num(req(en, "vertexCount")), ring.size(), "vertexCount of " + req(en, "id"));
      assertEquals(
          Long.parseLong((String) req(en, "area2Mm2")),
          Area.twiceAreaMm2(actual.polygon()),
          "area2Mm2 of " + req(en, "id"));
      Object contains = opt(en, "contains");
      if (contains != null) {
        for (Object pt : arr(contains)) {
          assertTrue(
              ring.contains(mmPoint(arr(pt))), "neighbour " + req(en, "id") + " contains " + pt);
        }
      }
    }
    if (r != null) {
      for (Object o : arr(req(r, "neighbours"))) {
        Map<String, Object> rn = obj(o);
        SplitOutcome.NeighbourUpdate actual =
            split.neighbours().stream()
                .filter(nu -> nu.id().equals(req(rn, "id")))
                .findFirst()
                .orElseThrow();
        assertEquals(
            canonical(mmPoints(arr(req(rn, "ring")))),
            canonical(closedMm(actual.polygon())),
            "results.json ring of neighbour " + req(rn, "id"));
        assertEquals(req(rn, "changed"), actual.changed(), "changed flag of " + req(rn, "id"));
      }
    }
    checkSetInvariants(split);
  }

  private static void assertSplit(
      ValidPolygon original,
      SplitOutcome outcome,
      Map<String, Object> expected,
      @Nullable Map<String, Object> r) {
    if (!(Boolean) req(expected, "ok")) {
      SplitReason reason = assertReason(outcome, (String) req(expected, "reason"));
      Object lineIndex = opt(expected, "lineIndex");
      if (lineIndex != null) {
        assertEquals(num(lineIndex), reason.lineIndex(), "lineIndex");
      }
      Object lineReason = opt(expected, "lineReason");
      if (lineReason != null) {
        assertEquals(lineReason, reason.lineReason(), "lineReason");
      }
      return;
    }
    if (!(outcome instanceof SplitOutcome.Split split)) {
      fail("expected a split, got " + outcome);
      return;
    }
    assertEquals(num(req(expected, "pieceCount")), split.pieces().size(), "pieceCount");
    Object areas = opt(expected, "pieceAreas2Mm2");
    if (areas != null) {
      List<Long> want = new ArrayList<>();
      arr(areas).forEach(a -> want.add(Long.parseLong((String) a)));
      List<Long> got = new ArrayList<>();
      split.pieces().forEach(p -> got.add(p.twiceAreaMm2()));
      Collections.sort(got);
      assertEquals(want, got, "pieceAreas2Mm2 (sorted)");
    }
    Object parentArea = opt(expected, "parentArea2Mm2");
    if (parentArea != null) {
      assertEquals(
          Long.parseLong((String) parentArea), split.parent().twiceAreaMm2(), "parentArea2Mm2");
    }
    Object inserted = opt(expected, "inserted");
    if (inserted != null) {
      List<List<Long>> got = new ArrayList<>();
      split.inserted().forEach(c -> got.add(List.of(mm(c.x), mm(c.y))));
      assertEquals(mmPoints(arr(inserted)), got, "inserted");
    }
    if (r != null) {
      List<List<List<Long>>> want = new ArrayList<>();
      arr(req(r, "pieces")).forEach(p -> want.add(canonical(mmPoints(arr(req(obj(p), "ring"))))));
      List<List<List<Long>>> got = new ArrayList<>();
      split.pieces().forEach(p -> got.add(closedMm(p)));
      assertEquals(want, got, "results.json piece rings (in order)");
      assertEquals(
          canonical(mmPoints(arr(req(obj(req(r, "parent")), "ring")))),
          closedMm(split.parent()),
          "results.json parent ring");
    }
    checkConservation(original, split);
  }

  /** splitConservation: exact against the parent with inserted vertices, bounded otherwise. */
  private static void checkConservation(ValidPolygon original, SplitOutcome.Split split) {
    long sum = 0;
    for (ValidPolygon p : split.pieces()) {
      sum += p.twiceAreaMm2();
      assertTrue(new IsValidOp(p.polygon()).isValid(), "piece valid by JTS: " + p);
    }
    assertEquals(split.parent().twiceAreaMm2(), sum, "pieces sum to the parent with inserted");
    double change = Math.abs(split.parent().twiceAreaMm2() - original.twiceAreaMm2());
    assertTrue(
        change <= SplitPlanner.areaChangeBoundDoubledMm2(split.boundaryInsertions()) + 1e-6,
        () -> "area change " + change + " within the bound");
    for (int i = 0; i < split.pieces().size(); i++) {
      for (int j = i + 1; j < split.pieces().size(); j++) {
        assertTrue(
            !Overlap.interiorsIntersect(
                split.pieces().get(i).polygon(), split.pieces().get(j).polygon()),
            "pieces " + i + " and " + j + " do not overlap");
      }
    }
  }

  private static void checkSetInvariants(SplitOutcome.Split split) {
    List<Polygon> all = new ArrayList<>();
    split.pieces().forEach(p -> all.add(p.polygon()));
    split.neighbours().forEach(n -> all.add(n.polygon()));
    assertEquals(List.of(), ActiveSet.check(all, new GeometryRules(0, 1000)), "active set");
  }

  // ---- snap (extra) -----------------------------------------------------------------------

  private void runSnap(String category, Map<String, Object> c, @Nullable Map<String, Object> r) {
    Map<String, Object> input = obj(req(c, "input"));
    Map<String, Object> expected = obj(req(c, "expected"));
    List<Coordinate> ring = metres(arr(req(input, "ring")));
    Coordinate[] closed = ring.toArray(Coordinate[]::new);
    Polygon raw =
        new GeometryFactory(new PrecisionModel(), CanonicalGrid.SRID).createPolygon(closed);
    Polygon snapped = (Polygon) CanonicalGrid.snap(raw);
    assertTrue(CanonicalGrid.isOnGrid(snapped), "snapped polygon is on the grid");
    assertEquals(mmPoints(arr(req(expected, "snappedRing"))), closedMm(snapped), "snapped ring");
    Validation direct = PolygonValidator.validateRing(ring);
    assertReason(direct, (String) req(expected, "unsnappedReason"));
    assertReason(
        PolygonValidator.validateInput(List.<Coordinate[]>of(closed), GeometryRules.DEFAULT),
        (String) req(expected, "unsnappedReason"));
    Validation viaSnap = PolygonValidator.validate(snapped, GeometryRules.DEFAULT);
    if ((Boolean) req(expected, "snappedOk")) {
      assertValid(viaSnap);
    } else {
      assertReason(viaSnap, (String) req(expected, "snappedReason"));
    }
  }

  // ---- helpers ----------------------------------------------------------------------------

  private static Validation.Valid assertValid(Validation v) {
    if (v instanceof Validation.Valid valid) {
      return valid;
    }
    throw new AssertionError("expected valid, got " + v);
  }

  private static void assertReason(Validation v, String code) {
    if (!(v instanceof Validation.Invalid invalid)) {
      throw new AssertionError("expected " + code + ", got " + v);
    }
    assertEquals(1, invalid.reasons().size(), "one reason");
    assertEquals(code, invalid.reasons().get(0).code(), "reason");
  }

  private static SplitReason assertReason(SplitOutcome outcome, String code) {
    if (!(outcome instanceof SplitOutcome.Rejected rejected)) {
      throw new AssertionError("expected " + code + ", got " + outcome);
    }
    assertEquals(1, rejected.reasons().size(), "one reason");
    assertEquals(code, rejected.reason().code(), () -> "reason: " + rejected.reason().message());
    return rejected.reason();
  }

  private static GeometryRules rules(Map<String, Object> input) {
    Object min = opt(input, "minAreaMm2");
    if (min == null) {
      return GeometryRules.DEFAULT;
    }
    return new GeometryRules(
        new java.math.BigDecimal(((Double) min).longValue()).movePointLeft(6).doubleValue(), 1000);
  }

  private static ValidPolygon parent(List<Object> ring) {
    return assertValid(PolygonValidator.validateRing(metres(ring))).polygon();
  }

  private static LineString line(List<Object> points) {
    return CanonicalGrid.FACTORY.createLineString(metres(points).toArray(Coordinate[]::new));
  }

  private static Polygon polygon(List<Coordinate> closedRing) {
    return CanonicalGrid.FACTORY.createPolygon(closedRing.toArray(Coordinate[]::new));
  }

  /** mm (possibly fractional) to metres as the nearest double of the exact decimal. */
  private static List<Coordinate> metres(List<Object> ring) {
    List<Coordinate> out = new ArrayList<>();
    for (Object p : ring) {
      List<Object> xy = arr(p);
      out.add(new Coordinate(toMetres((Double) xy.get(0)), toMetres((Double) xy.get(1))));
    }
    return out;
  }

  private static double toMetres(double mm) {
    return new java.math.BigDecimal(Double.toString(mm)).movePointLeft(3).doubleValue();
  }

  private static long mm(double metres) {
    return Math.round(metres * CanonicalGrid.SCALE);
  }

  private static List<Long> mmPoint(List<Object> xy) {
    return List.of(((Double) xy.get(0)).longValue(), ((Double) xy.get(1)).longValue());
  }

  private static List<List<Long>> mmPoints(List<Object> points) {
    List<List<Long>> out = new ArrayList<>();
    points.forEach(p -> out.add(mmPoint(arr(p))));
    return out;
  }

  private static List<List<Long>> closedMm(ValidPolygon p) {
    return closedMm(p.polygon());
  }

  private static List<List<Long>> closedMm(Polygon p) {
    List<List<Long>> out = new ArrayList<>();
    for (Coordinate c : p.getExteriorRing().getCoordinates()) {
      out.add(List.of(mm(c.x), mm(c.y)));
    }
    return out;
  }

  private static List<List<Long>> openMm(Polygon p) {
    List<List<Long>> closed = closedMm(p);
    return closed.subList(0, closed.size() - 1);
  }

  /** Closed ring in canonical form: counter-clockwise, from the smallest vertex, closed. */
  private static List<List<Long>> canonical(List<List<Long>> closed) {
    List<GridPoint> open = new ArrayList<>();
    for (int i = 0; i + 1 < closed.size(); i++) {
      open.add(new GridPoint(closed.get(i).get(0), closed.get(i).get(1)));
    }
    if (Exact.twiceSignedArea(open) < 0) {
      Collections.reverse(open);
    }
    List<GridPoint> rotated = Exact.rotateToSmallest(open);
    List<List<Long>> out = new ArrayList<>();
    rotated.forEach(g -> out.add(List.of(g.x(), g.y())));
    out.add(out.get(0));
    return out;
  }

  private static boolean jtsValidMm(List<Object> ring) {
    List<Coordinate> cs = new ArrayList<>();
    for (Object p : ring) {
      List<Object> xy = arr(p);
      cs.add(new Coordinate((Double) xy.get(0), (Double) xy.get(1)));
    }
    if (cs.isEmpty()) {
      return new IsValidOp(MM_FACTORY.createPolygon()).isValid();
    }
    if (!cs.get(0).equals2D(cs.get(cs.size() - 1))) {
      cs.add(new Coordinate(cs.get(0)));
    }
    try {
      return new IsValidOp(MM_FACTORY.createPolygon(cs.toArray(Coordinate[]::new))).isValid();
    } catch (IllegalArgumentException tooFewPoints) {
      return false;
    }
  }

  private static int num(Object o) {
    return ((Double) o).intValue();
  }

  private static Object read(Path path) {
    try {
      return MiniJson.parse(Files.readString(path, StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
