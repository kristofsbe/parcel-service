package be.kristofs.parcels.core.geometry;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.locationtech.jts.algorithm.Orientation;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.operation.valid.IsValidOp;

/** Properties of the validator over generated rings, valid and broken. */
class ValidatorPropertyTest {

  private static final GeometryFactory MM = new GeometryFactory(new PrecisionModel(), 0);

  /**
   * On integer rings inside the extent, validateRing agrees with JTS IsValidOp on the same
   * millimetre coordinates ({@code grid.json} {@code validity.jts}). Valid output is canonical
   * (counter-clockwise, smallest vertex first, no repeats), valid by JTS in millimetres and in
   * metres, has the exact area, and validating it again gives the same polygon.
   */
  @ParameterizedTest(name = "seed {0}")
  @MethodSource("be.kristofs.parcels.core.geometry.PropertySupport#seeds")
  void validateRingMatchesJtsAndIsCanonical(long seed) {
    int valid = 0;
    int invalid = 0;
    for (int i = 0; i < PropertySupport.CASES_PER_SEED; i++) {
      Gen gen = new Gen(PropertySupport.caseRandom(seed, i));
      List<GridPoint> ring = mutated(gen, openRing(gen.polygon()));
      PropertySupport.Case c = new PropertySupport.Case(seed, i).with("ring (mm)", ring);
      List<Coordinate> metres = new ArrayList<>();
      ring.forEach(p -> metres.add(p.toCoordinate()));
      Validation v = PolygonValidator.validateRing(metres);
      boolean jts = jtsValidMm(ring);
      c.check(
          (v instanceof Validation.Valid) == jts,
          () -> "validateRing " + v + " agrees with JTS IsValidOp in mm (" + jts + ")");
      if (v instanceof Validation.Valid ok) {
        valid++;
        ValidPolygon p = ok.polygon();
        Polygon out = p.polygon();
        c.with("output", out);
        c.check(CanonicalGrid.isOnGrid(out) && out.getSRID() == CanonicalGrid.SRID, "on grid");
        c.check(Orientation.isCCW(out.getExteriorRing().getCoordinates()), "counter-clockwise");
        List<GridPoint> r = p.ring();
        c.check(new HashSet<>(r).size() == r.size(), "no repeated vertices");
        c.check(r.get(0).equals(Collections.min(r, GridPoint.LEXICOGRAPHIC)), "smallest first");
        c.check(new IsValidOp(out).isValid(), "valid by JTS in metres");
        c.check(p.twiceAreaMm2() == Area.twiceAreaMm2(out), "exact area matches Area");
        double jtsArea2 = Math.abs(Cutter.mmPolygon(r).getArea()) * 2;
        c.check(
            Math.abs(jtsArea2 - p.twiceAreaMm2()) <= 1e-9 * jtsArea2 + 1,
            () -> "area close to JTS: " + jtsArea2 + " vs " + p.twiceAreaMm2());
        Validation again = PolygonValidator.validateRing(p.positions());
        c.check(
            again instanceof Validation.Valid a2 && a2.polygon().equals(p),
            "validating is idempotent");
      } else {
        invalid++;
      }
    }
    int v = valid;
    int iv = invalid;
    assertTrue(
        v >= PropertySupport.CASES_PER_SEED / 4 && iv >= PropertySupport.CASES_PER_SEED / 10,
        () -> "not meaningful: valid " + v + ", invalid " + iv + ", seed " + seed);
  }

  /**
   * Off-grid input: validateInput refuses it with non-integer-coordinate (or agrees with validate
   * when it happens to be on the grid); snapping lands on the grid and is idempotent; a valid
   * snapped polygon is on the grid and at least the minimum area.
   */
  @ParameterizedTest(name = "seed {0}")
  @MethodSource("be.kristofs.parcels.core.geometry.PropertySupport#seeds")
  void snappedInputIsCanonical(long seed) {
    GeometryRules rules = GeometryRules.DEFAULT;
    int valid = 0;
    for (int i = 0; i < PropertySupport.CASES_PER_SEED; i++) {
      Gen gen = new Gen(PropertySupport.caseRandom(seed, i));
      Polygon raw = gen.perturbed(gen.polygon());
      PropertySupport.Case c = new PropertySupport.Case(seed, i).with("input", raw);
      Polygon snapped = (Polygon) CanonicalGrid.snap(raw);
      c.with("snapped", snapped);
      c.check(CanonicalGrid.isOnGrid(snapped), "snap lands on the grid");
      c.check(
          CanonicalGrid.snap(snapped).equalsExact(snapped),
          "snapping a snapped polygon is a no-op");
      Validation viaInput =
          PolygonValidator.validateInput(
              List.<Coordinate[]>of(raw.getExteriorRing().getCoordinates()), rules);
      if (CanonicalGrid.isOnGrid(raw)) {
        c.check(
            viaInput.equals(PolygonValidator.validate(raw, rules)), "on-grid input as validate");
      } else {
        c.check(
            viaInput instanceof Validation.Invalid inv
                && inv.reasons().get(0).code().equals(GeometryReason.NON_INTEGER_COORDINATE),
            "off-grid input refused, not snapped");
      }
      Validation viaSnap = PolygonValidator.validate(snapped, rules);
      if (viaSnap instanceof Validation.Valid ok) {
        valid++;
        c.check(CanonicalGrid.isOnGrid(ok.polygon().polygon()), "valid output on the grid");
        c.check(ok.polygon().areaM2() >= rules.minAreaM2(), "at least the minimum area");
      }
    }
    int v = valid;
    assertTrue(v >= PropertySupport.CASES_PER_SEED / 4, () -> "too few valid: " + v);
  }

  /** Breaks some rings: moved vertex, vertex onto another vertex or edge, reversed, rotated. */
  private static List<GridPoint> mutated(Gen gen, List<GridPoint> ring) {
    List<GridPoint> out = new ArrayList<>(ring);
    int n = out.size();
    switch (gen.r.nextInt(8)) {
      case 0 -> {
        // Move one vertex somewhere near the polygon (often a crossing).
        GridPoint a = out.get(gen.r.nextInt(n));
        GridPoint b = out.get(gen.r.nextInt(n));
        out.set(gen.r.nextInt(n), new GridPoint((a.x() + b.x()) / 2 + 7, (a.y() + b.y()) / 2 - 3));
      }
      case 1 -> {
        // A vertex onto another, non-adjacent vertex (duplicate) when possible.
        if (n >= 4) {
          out.set(0, out.get(2));
        }
      }
      case 2 -> {
        // A vertex exactly onto the middle of a non-adjacent edge (self-touch) when it is a grid
        // point.
        if (n >= 4) {
          GridPoint a = out.get(1);
          GridPoint b = out.get(2);
          if ((a.x() + b.x()) % 2 == 0 && (a.y() + b.y()) % 2 == 0) {
            out.set(n - 1, new GridPoint((a.x() + b.x()) / 2, (a.y() + b.y()) / 2));
          }
        }
      }
      case 3 -> Collections.swap(out, 0, n / 2);
      default -> {
        // Unchanged shape; maybe a repeated vertex.
        if (gen.r.nextBoolean()) {
          out.add(gen.r.nextInt(n), out.get(gen.r.nextInt(n)));
        }
      }
    }
    if (gen.r.nextBoolean()) {
      Collections.reverse(out);
    }
    Collections.rotate(out, gen.r.nextInt(out.size()));
    if (gen.r.nextBoolean()) {
      out.add(out.get(0)); // closed input
    }
    return out;
  }

  private static List<GridPoint> openRing(Polygon p) {
    Coordinate[] cs = p.getExteriorRing().getCoordinates();
    List<GridPoint> out = new ArrayList<>();
    for (int i = 0; i + 1 < cs.length; i++) {
      out.add(GridPoint.snap(cs[i]));
    }
    return out;
  }

  private static boolean jtsValidMm(List<GridPoint> ring) {
    List<Coordinate> cs = new ArrayList<>();
    ring.forEach(g -> cs.add(new Coordinate(g.x(), g.y())));
    if (!cs.get(0).equals2D(cs.get(cs.size() - 1))) {
      cs.add(new Coordinate(cs.get(0)));
    }
    try {
      return new IsValidOp(MM.createPolygon(cs.toArray(Coordinate[]::new))).isValid();
    } catch (IllegalArgumentException tooFew) {
      return false;
    }
  }
}
