package be.kristofs.parcels.core.geometry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;

/** The public entry points the API and persistence layers call, beyond the fixture corpus. */
class CoreApiTest {

  private static Polygon square(double x0, double y0, double size) {
    return CanonicalGrid.FACTORY.createPolygon(
        new Coordinate[] {
          new Coordinate(x0, y0),
          new Coordinate(x0 + size, y0),
          new Coordinate(x0 + size, y0 + size),
          new Coordinate(x0, y0 + size),
          new Coordinate(x0, y0)
        });
  }

  private static LineString line(double x0, double y0, double x1, double y1) {
    return CanonicalGrid.FACTORY.createLineString(
        new Coordinate[] {new Coordinate(x0, y0), new Coordinate(x1, y1)});
  }

  private static ValidPolygon valid(Polygon p) {
    return ((Validation.Valid) PolygonValidator.validate(p, GeometryRules.DEFAULT)).polygon();
  }

  private static String code(Validation v) {
    return ((Validation.Invalid) v).reasons().get(0).code();
  }

  @Test
  void validPolygonCannotBeConstructedOutsideTheValidator() {
    for (Constructor<?> c : ValidPolygon.class.getDeclaredConstructors()) {
      assertFalse(Modifier.isPublic(c.getModifiers()) || Modifier.isProtected(c.getModifiers()));
      assertEquals(PolygonValidator.Proof.class, c.getParameterTypes()[0]);
    }
    for (Constructor<?> c : PolygonValidator.Proof.class.getDeclaredConstructors()) {
      assertTrue(Modifier.isPrivate(c.getModifiers()), "only the validator makes a Proof");
    }
    assertTrue(Modifier.isFinal(ValidPolygon.class.getModifiers()));
  }

  @Test
  void snappingIsExplicitAndLandsOnTheGrid() {
    assertEquals(650000.0, CanonicalGrid.snap(650000.0004));
    assertEquals(650000.001, CanonicalGrid.snap(650000.0006));
    Polygon raw = square(650000.0004, 670000.0006, 100);
    assertFalse(CanonicalGrid.isOnGrid(raw));
    Polygon snapped = (Polygon) CanonicalGrid.snap(raw);
    assertTrue(CanonicalGrid.isOnGrid(snapped));
    assertEquals(CanonicalGrid.SRID, snapped.getSRID());
    assertEquals(new Coordinate(650000.0, 670000.001), snapped.getCoordinates()[0]);
    assertEquals(
        GeometryReason.NON_INTEGER_COORDINATE,
        code(PolygonValidator.validate(raw, GeometryRules.DEFAULT)));
    assertEquals(
        GeometryReason.NON_INTEGER_COORDINATE,
        code(
            PolygonValidator.validateInput(
                List.<Coordinate[]>of(raw.getExteriorRing().getCoordinates()),
                GeometryRules.DEFAULT)));
    assertInstanceOf(
        Validation.Valid.class, PolygonValidator.validate(snapped, GeometryRules.DEFAULT));
  }

  @Test
  void serverChecksComeOnTopOfTheFixtureValidate() {
    Polygon small = square(650000, 670000, 0.9); // 0.81 m²
    assertInstanceOf(
        Validation.Valid.class, PolygonValidator.validateRing(List.of(small.getCoordinates())));
    assertEquals(
        GeometryReason.BELOW_MINIMUM_AREA,
        code(PolygonValidator.validate(small, GeometryRules.DEFAULT)));
    assertEquals(
        GeometryReason.TOO_MANY_POSITIONS,
        code(PolygonValidator.validate(square(650000, 670000, 10), new GeometryRules(1, 3))));
    Polygon withHole =
        CanonicalGrid.FACTORY.createPolygon(
            square(650000, 670000, 100).getExteriorRing(),
            new org.locationtech.jts.geom.LinearRing[] {
              square(650010, 670010, 10).getExteriorRing()
            });
    assertEquals(
        GeometryReason.HOLES_NOT_SUPPORTED,
        code(PolygonValidator.validate(withHole, GeometryRules.DEFAULT)));
  }

  @Test
  void inputChecksReachTheDomainAsReasonCodes() {
    Coordinate[] open = {
      new Coordinate(650000, 670000),
      new Coordinate(650100, 670000),
      new Coordinate(650100, 670100),
      new Coordinate(650000, 670100)
    };
    assertEquals(
        GeometryReason.NOT_CLOSED,
        code(PolygonValidator.validateInput(List.<Coordinate[]>of(open), GeometryRules.DEFAULT)));
    Coordinate[] three = {open[0], open[1], open[0]};
    assertEquals(
        GeometryReason.GEOJSON_INVALID,
        code(PolygonValidator.validateInput(List.<Coordinate[]>of(three), GeometryRules.DEFAULT)));
    Coordinate[] closed = {open[0], open[1], open[2], open[3], open[0]};
    assertEquals(
        GeometryReason.HOLES_NOT_SUPPORTED,
        code(
            PolygonValidator.validateInput(
                List.<Coordinate[]>of(closed, closed), GeometryRules.DEFAULT)));
  }

  @Test
  void splitUsesCutCodesForOneLineAndPlanCodesOtherwise() {
    ValidPolygon parent = valid(square(650000, 670000, 100));
    LineString inside = line(650050, 670050, 650050, 670150);
    SplitOutcome one = SplitPlanner.split(parent, List.of(inside), GeometryRules.DEFAULT);
    assertEquals(SplitReason.CUT_ENDPOINT_INSIDE, ((SplitOutcome.Rejected) one).reason().code());
    SplitOutcome two =
        SplitPlanner.split(
            parent, List.of(line(650020, 669990, 650020, 670110), inside), GeometryRules.DEFAULT);
    SplitReason reason = ((SplitOutcome.Rejected) two).reason();
    assertEquals(SplitReason.PLAN_LINE_INVALID, reason.code());
    assertEquals(1, reason.lineIndex());
    assertEquals(SplitReason.CUT_ENDPOINT_INSIDE, reason.lineReason());
    assertEquals(
        SplitReason.PLAN_EMPTY,
        ((SplitOutcome.Rejected) SplitPlanner.split(parent, List.of(), GeometryRules.DEFAULT))
            .reason()
            .code());
  }

  @Test
  void planInSetUsesPlanCodesForOneLine() {
    Polygon a = square(650000, 670000, 100);
    List<SetMember> set = List.of(new SetMember("a", a));
    LineString inside = line(650050, 670050, 650050, 670150);
    SplitReason reason =
        ((SplitOutcome.Rejected)
                SplitPlanner.planInSet(set, "a", List.of(positions(inside)), GeometryRules.DEFAULT))
            .reason();
    assertEquals(SplitReason.PLAN_LINE_INVALID, reason.code());
    assertEquals(0, reason.lineIndex());
    assertEquals(SplitReason.CUT_ENDPOINT_INSIDE, reason.lineReason());
    assertEquals(
        SplitReason.CUT_ENDPOINT_INSIDE,
        ((SplitOutcome.Rejected)
                SplitPlanner.splitInSet(set, "a", List.of(inside), GeometryRules.DEFAULT))
            .reason()
            .code());
    assertEquals(
        SplitReason.PLAN_EMPTY,
        ((SplitOutcome.Rejected) SplitPlanner.planInSet(set, "a", List.of(), GeometryRules.DEFAULT))
            .reason()
            .code());
    SplitOutcome ok =
        SplitPlanner.planInSet(
            set,
            "a",
            List.of(positions(line(650050, 669990, 650050, 670110))),
            GeometryRules.DEFAULT);
    assertEquals(2, ((SplitOutcome.Split) ok).pieces().size());
  }

  /**
   * cut-point-count: fewer than 2 or more than 64 positions, counted before repeats are dropped;
   * after non-integer-coordinate, before out-of-extent.
   */
  @Test
  void planInSetCountsPositions() {
    List<SetMember> set = List.of(new SetMember("a", square(650000, 670000, 100)));
    Coordinate p = new Coordinate(649990, 670050);
    Coordinate q = new Coordinate(650110, 670050);
    List<Coordinate> repeated = new java.util.ArrayList<>();
    for (int i = 0; i < 64; i++) {
      repeated.add(p);
    }
    repeated.add(q);
    for (List<Coordinate> line :
        List.of(List.<Coordinate>of(), List.of(p), List.of(new Coordinate(1, 1)), repeated)) {
      assertEquals(SplitReason.CUT_POINT_COUNT, lineReason(set, line), () -> "" + line);
    }
    assertEquals(
        SplitReason.NON_INTEGER_COORDINATE,
        lineReason(set, List.of(new Coordinate(649990.0005, 670050))));
    // 64 positions, repeats dropped: a straight cut (fixtures 0.2.0 cutLine.repeatedPoints).
    assertTrue(
        SplitPlanner.planInSet(
                set, "a", List.of(repeated.subList(1, repeated.size())), GeometryRules.DEFAULT)
            instanceof SplitOutcome.Split);
    assertEquals(SplitReason.CUT_DEGENERATE_LINE, lineReason(set, List.of(p, p, p)));
    assertEquals(SplitReason.OUT_OF_EXTENT, lineReason(set, List.of(new Coordinate(1, 1), q)));
  }

  private static String lineReason(List<SetMember> set, List<Coordinate> line) {
    SplitReason reason =
        ((SplitOutcome.Rejected)
                SplitPlanner.planInSet(set, "a", List.of(line), GeometryRules.DEFAULT))
            .reason();
    assertEquals(SplitReason.PLAN_LINE_INVALID, reason.code());
    return String.valueOf(reason.lineReason());
  }

  private static List<Coordinate> positions(LineString line) {
    return List.of(line.getCoordinates());
  }

  @Test
  void splitInSetChecksIdsAndRecordsEdgeInsertions() {
    Polygon a = square(650000, 670000, 100);
    Polygon b = square(650100, 670000, 100);
    LineString cut = line(649990, 670030, 650110, 670030.001);
    SplitOutcome dup =
        SplitPlanner.splitInSet(
            List.of(new SetMember("a", a), new SetMember("a", b)),
            "a",
            List.of(cut),
            GeometryRules.DEFAULT);
    assertEquals(SplitReason.DUPLICATE_PARCEL_ID, ((SplitOutcome.Rejected) dup).reason().code());

    SplitOutcome.Split split =
        (SplitOutcome.Split)
            SplitPlanner.splitInSet(
                List.of(new SetMember("a", a), new SetMember("b", b)),
                "a",
                List.of(cut),
                GeometryRules.DEFAULT);
    assertEquals(2, split.pieces().size());
    assertEquals(
        List.of(
            new EdgeInsertion(
                new Coordinate(650100, 670000),
                new Coordinate(650100, 670100),
                new Coordinate(650100, 670030.001)),
            new EdgeInsertion(
                new Coordinate(650000, 670100),
                new Coordinate(650000, 670000),
                new Coordinate(650000, 670030))),
        split.boundaryInsertions());
    SplitOutcome.NeighbourUpdate nb = split.neighbours().get(0);
    assertTrue(nb.changed());
    assertEquals(5, nb.polygon().getNumPoints() - 1);
    List<Polygon> set =
        List.of(split.pieces().get(0).polygon(), split.pieces().get(1).polygon(), nb.polygon());
    assertEquals(List.of(), ActiveSet.check(set, GeometryRules.DEFAULT));
  }

  @Test
  void activeSetReportsInvalidMembersAndOverlaps() {
    Polygon a = square(650000, 670000, 100);
    Polygon overlapping = square(650050, 670000, 100);
    Polygon tiny = square(650300, 670000, 0.5);
    List<ActiveSet.Problem> problems =
        ActiveSet.check(List.of(a, overlapping, tiny), GeometryRules.DEFAULT);
    assertEquals(2, problems.size());
    ActiveSet.InvalidMember invalid = (ActiveSet.InvalidMember) problems.get(0);
    assertEquals(2, invalid.index());
    assertEquals(GeometryReason.BELOW_MINIMUM_AREA, invalid.reasons().get(0).code());
    ActiveSet.OverlappingPair pair = (ActiveSet.OverlappingPair) problems.get(1);
    assertEquals(0, pair.first());
    assertEquals(1, pair.second());
    assertEquals(5000.0, pair.overlap().getArea(), 1e-6);
    assertThrows(
        IllegalArgumentException.class,
        () -> ActiveSet.check(List.of(square(650000.0004, 670000, 10)), GeometryRules.DEFAULT));
  }

  @Test
  void overlapIgnoresSharedEdgesAndVerticesButNotContainment() {
    Polygon a = square(650000, 670000, 100);
    assertFalse(Overlap.interiorsIntersect(a, square(650100, 670000, 100)));
    assertFalse(Overlap.interiorsIntersect(a, square(650100, 670100, 100)));
    assertTrue(Overlap.interiorsIntersect(a, square(650010, 670010, 10)));
    assertTrue(Overlap.interiorsIntersect(a, a));
    assertTrue(Overlap.overlapGeometry(a, square(650100, 670000, 100)).isEmpty());
  }

  @Test
  void areaIsExact() {
    Polygon p = square(650000, 670000, 0.001);
    assertEquals(2, Area.twiceAreaMm2(p));
    assertEquals("0.000001", Area.formatM2(2));
    assertEquals(2_000_000, GeometryRules.DEFAULT.minTwiceAreaMm2());
    assertEquals(200_000, new GeometryRules(0.1, 1000).minTwiceAreaMm2());
  }
}
