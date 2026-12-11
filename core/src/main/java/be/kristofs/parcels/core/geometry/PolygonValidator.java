package be.kristofs.parcels.core.geometry;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.operation.valid.IsValidOp;

/**
 * Checks parcel shapes. The only way to get a {@link ValidPolygon}.
 *
 * <p>Three entry points, from strict to complete:
 *
 * <ul>
 *   <li>{@link #validateRing}: exactly the fixtures' {@code validate} (parcel-editor v0.1.1). One
 *       reason, the first failing check in {@code checkOrder}: {@code non-integer-coordinate},
 *       {@code out-of-extent}, {@code too-few-vertices}, {@code duplicate-vertex}, {@code
 *       zero-area}, {@code self-intersection}. Open or closed rings in either orientation;
 *       consecutive repeats are removed silently; no minimum area.
 *   <li>{@link #validate}: a parcel the service stores. Holes ({@code holes-not-supported}), more
 *       distinct positions than {@code maxVertices} ({@code too-many-positions}, checked first so a
 *       huge ring never reaches the quadratic checks), then {@link #validateRing}, then {@code
 *       below-minimum-area}, then validity of the polygon as IEEE doubles in metres, as PostGIS
 *       stores it ({@code self-intersection}).
 *   <li>{@link #validateInput}: rings as they arrive from GeoJSON: {@code geojson-invalid}, {@code
 *       not-closed}, {@code holes-not-supported}, then every position is snapped to the grid
 *       (ADR-001: all input is snapped before validation), then {@link #validate}.
 * </ul>
 *
 * <p>The canonical form ({@code grid.json} {@code ring}): counter-clockwise, starting at the
 * lexicographically smallest vertex (smallest x, then y), collinear vertices kept. Validating a
 * valid polygon again gives the same polygon.
 */
public final class PolygonValidator {

  /** Capability to construct a {@link ValidPolygon}; only this class can create one. */
  static final class Proof {
    private Proof() {}
  }

  private static final Proof PROOF = new Proof();

  private PolygonValidator() {}

  /** The fixtures' {@code validate} on a ring of positions in EPSG:3812 metres. */
  public static Validation validateRing(List<Coordinate> ring) {
    for (Coordinate c : ring) {
      if (!CanonicalGrid.isGridPoint(c)) {
        return invalid(
            GeometryReason.NON_INTEGER_COORDINATE,
            "a coordinate is not a whole number of millimetres",
            finite(c));
      }
    }
    for (Coordinate c : ring) {
      if (!CanonicalGrid.inExtent(c)) {
        return invalid(
            GeometryReason.OUT_OF_EXTENT,
            String.format(
                Locale.ROOT,
                "a position is outside the EPSG:3812 extent x [%d, %d] mm, y [%d, %d] mm",
                CanonicalGrid.MIN_X_MM,
                CanonicalGrid.MAX_X_MM,
                CanonicalGrid.MIN_Y_MM,
                CanonicalGrid.MAX_Y_MM),
            c);
      }
    }
    List<GridPoint> points = new ArrayList<>(ring.size());
    for (Coordinate c : ring) {
      points.add(GridPoint.snap(c));
    }
    return validateGrid(points);
  }

  /** {@link #validateRing} on grid points (already checked for grid and extent). */
  static Validation validateGrid(List<GridPoint> input) {
    List<GridPoint> points = Exact.withoutConsecutiveDuplicatesRing(input);
    if (points.size() < 3) {
      return invalid(GeometryReason.TOO_FEW_VERTICES, "fewer than 3 distinct vertices", null);
    }
    GridPoint duplicate = Exact.firstDuplicate(points);
    if (duplicate != null) {
      return invalid(
          GeometryReason.DUPLICATE_VERTEX,
          "the ring visits a vertex twice",
          duplicate.toCoordinate());
    }
    if (Exact.allCollinear(points)) {
      return invalid(GeometryReason.ZERO_AREA, "all vertices are collinear", null);
    }
    GridPoint crossing = Exact.firstSelfIntersection(points);
    if (crossing != null) {
      return invalid(
          GeometryReason.SELF_INTERSECTION,
          "two edges cross or touch, or an edge folds back",
          crossing.toCoordinate());
    }
    long twiceArea = Exact.twiceSignedArea(points);
    if (twiceArea < 0) {
      points = new ArrayList<>(points);
      Collections.reverse(points);
      twiceArea = -twiceArea;
    }
    return new Validation.Valid(new ValidPolygon(PROOF, Exact.rotateToSmallest(points), twiceArea));
  }

  /** A parcel the service stores: see the class comment. Positions must already be on the grid. */
  public static Validation validate(Polygon polygon, GeometryRules rules) {
    if (polygon.isEmpty()) {
      return invalid(GeometryReason.TOO_FEW_VERTICES, "the polygon has no positions", null);
    }
    if (polygon.getNumInteriorRing() > 0) {
      return invalid(
          GeometryReason.HOLES_NOT_SUPPORTED,
          "the polygon has " + polygon.getNumInteriorRing() + " hole(s); parcels have one ring",
          polygon.getInteriorRingN(0).getCoordinateN(0));
    }
    List<Coordinate> shell = Arrays.asList(polygon.getExteriorRing().getCoordinates());
    int distinct = distinctConsecutive(shell);
    if (distinct > rules.maxVertices()) {
      return invalid(
          GeometryReason.TOO_MANY_POSITIONS,
          distinct + " distinct positions; at most " + rules.maxVertices(),
          null);
    }
    Validation result = validateRing(shell);
    if (!(result instanceof Validation.Valid valid)) {
      return result;
    }
    ValidPolygon vp = valid.polygon();
    if (vp.twiceAreaMm2() < rules.minTwiceAreaMm2()) {
      return invalid(
          GeometryReason.BELOW_MINIMUM_AREA,
          String.format(
              Locale.ROOT,
              "area %s m² is below the minimum %s m²",
              Area.formatM2(vp.twiceAreaMm2()),
              rules.minAreaM2()),
          null);
    }
    var doubles = new IsValidOp(vp.polygon()).getValidationError();
    if (doubles != null) {
      return invalid(
          GeometryReason.SELF_INTERSECTION,
          "the ring is not valid as IEEE doubles in metres (as PostGIS stores it): "
              + doubles.getMessage(),
          doubles.getCoordinate());
    }
    return result;
  }

  /**
   * Rings as parsed from GeoJSON (shell first, then holes), in EPSG:3812 metres: the parse checks,
   * then an explicit snap to the grid, then {@link #validate}.
   */
  public static Validation validateInput(List<Coordinate[]> rings, GeometryRules rules) {
    if (rings.isEmpty()) {
      return invalid(GeometryReason.GEOJSON_INVALID, "a polygon needs one ring", null);
    }
    for (Coordinate[] ring : rings) {
      if (ring.length < 4) {
        return invalid(GeometryReason.GEOJSON_INVALID, "a ring needs at least 4 positions", null);
      }
      for (Coordinate c : ring) {
        if (!Double.isFinite(c.x) || !Double.isFinite(c.y)) {
          return invalid(GeometryReason.GEOJSON_INVALID, "positions must be finite", null);
        }
      }
    }
    for (Coordinate[] ring : rings) {
      if (!ring[0].equals2D(ring[ring.length - 1])) {
        return invalid(
            GeometryReason.NOT_CLOSED,
            "the first and last positions of a ring differ",
            ring[ring.length - 1]);
      }
    }
    if (rings.size() > 1) {
      return invalid(
          GeometryReason.HOLES_NOT_SUPPORTED,
          "the polygon has " + (rings.size() - 1) + " hole(s); parcels have one ring",
          rings.get(1)[0]);
    }
    Coordinate[] snapped = new Coordinate[rings.get(0).length];
    for (int i = 0; i < snapped.length; i++) {
      Coordinate c = rings.get(0)[i];
      snapped[i] = new Coordinate(CanonicalGrid.snap(c.x), CanonicalGrid.snap(c.y));
    }
    return validate(CanonicalGrid.FACTORY.createPolygon(snapped), rules);
  }

  private static int distinctConsecutive(List<Coordinate> ring) {
    int count = 0;
    Coordinate previous = null;
    for (Coordinate c : ring) {
      if (previous == null || !previous.equals2D(c)) {
        count++;
      }
      previous = c;
    }
    if (count > 1 && ring.get(0).equals2D(ring.get(ring.size() - 1))) {
      count--;
    }
    return count;
  }

  private static @Nullable Coordinate finite(Coordinate c) {
    return Double.isFinite(c.x) && Double.isFinite(c.y) ? c : null;
  }

  private static Validation invalid(String code, String message, @Nullable Coordinate at) {
    return new Validation.Invalid(List.of(new GeometryReason(code, message, at)));
  }
}
