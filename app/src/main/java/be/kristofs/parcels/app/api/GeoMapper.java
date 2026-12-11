package be.kristofs.parcels.app.api;

import be.kristofs.parcels.adapters.persistence.OverlapConflict;
import be.kristofs.parcels.adapters.persistence.StoredParcel;
import be.kristofs.parcels.app.api.RequestReader.Position;
import be.kristofs.parcels.app.api.dto.Dtos;
import be.kristofs.parcels.core.geometry.Area;
import be.kristofs.parcels.core.geometry.CanonicalGrid;
import be.kristofs.parcels.core.geometry.GeometryReason;
import be.kristofs.parcels.core.geometry.GeometryRules;
import be.kristofs.parcels.core.geometry.PolygonValidator;
import be.kristofs.parcels.core.geometry.SplitReason;
import be.kristofs.parcels.core.geometry.ValidPolygon;
import be.kristofs.parcels.core.geometry.Validation;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.locationtech.jts.algorithm.Orientation;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.CoordinateArrays;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.MultiPolygon;
import org.locationtech.jts.geom.Polygon;

/**
 * The hand-written mapper between GeoJSON in the request CRS and core's types on the canonical grid
 * (EPSG:3812 metres, whole millimetres). No jts-io-common: positions are mapped one by one.
 *
 * <p>Input: EPSG:3812 must already be on the grid; a value with more than 3 decimals is {@code
 * non-integer-coordinate} (checked on the exact decimal). WGS84 is projected and rounded to the
 * grid ({@link GridProjection#toGridMm}). Output: EPSG:3812 with at most 3 decimals, WGS84 with 9
 * decimals ({@link GridProjection#fromGrid}); rings as stored, which is canonical form.
 */
final class GeoMapper {

  private static final BigDecimal TWICE_MM2_PER_M2 = BigDecimal.valueOf(2_000_000);

  private final Crs crs;

  GeoMapper(Crs crs) {
    this.crs = crs;
  }

  // ---- Input ----

  /**
   * Validates a polygon as sent: the parse checks of the fixtures on the positions as sent ({@code
   * geojson-invalid}, {@code not-closed}, {@code holes-not-supported}), then core's {@link
   * PolygonValidator#validateInput} on the grid. One reason, the first in check order.
   *
   * @throws ApiProblem 422 {@code invalid-geometry}
   */
  ValidPolygon polygon(List<List<Position>> rings, GeometryRules rules) {
    if (rings.isEmpty()) {
      throw invalid(GeometryReason.GEOJSON_INVALID, "a polygon needs one ring", null);
    }
    for (List<Position> ring : rings) {
      if (ring.size() < 4) {
        throw invalid(GeometryReason.GEOJSON_INVALID, "a ring needs at least 4 positions", null);
      }
      for (Position p : ring) {
        if (!Double.isFinite(p.x().doubleValue()) || !Double.isFinite(p.y().doubleValue())) {
          throw invalid(GeometryReason.GEOJSON_INVALID, "positions must be finite", null);
        }
      }
    }
    for (List<Position> ring : rings) {
      Position first = ring.get(0);
      Position last = ring.get(ring.size() - 1);
      if (first.x().compareTo(last.x()) != 0 || first.y().compareTo(last.y()) != 0) {
        throw invalid(
            GeometryReason.NOT_CLOSED,
            "the first and last positions of a ring differ",
            List.of(last.x(), last.y()));
      }
    }
    if (rings.size() > 1) {
      Position at = rings.get(1).get(0);
      throw invalid(
          GeometryReason.HOLES_NOT_SUPPORTED,
          "the polygon has " + (rings.size() - 1) + " hole(s); parcels have one ring",
          List.of(at.x(), at.y()));
    }
    List<Position> shell = rings.get(0);
    Coordinate[] grid = new Coordinate[shell.size()];
    for (int i = 0; i < grid.length; i++) {
      grid[i] = toGridForPolygon(shell.get(i));
    }
    return switch (PolygonValidator.validateInput(List.<Coordinate[]>of(grid), rules)) {
      case Validation.Valid valid -> valid.polygon();
      case Validation.Invalid refused -> {
        GeometryReason r = refused.reasons().get(0);
        Coordinate at = r.position();
        throw invalid(r.code(), r.message(), at == null ? null : position(at.x, at.y));
      }
    };
  }

  /**
   * Cut lines on the grid. A coordinate core must refuse as {@code non-integer-coordinate} (an
   * EPSG:3812 value with more than 3 decimals) becomes NaN; a WGS84 position that cannot be
   * projected becomes (0, 0), which is {@code out-of-extent}.
   */
  List<LineString> lines(List<List<Position>> lines) {
    List<LineString> out = new ArrayList<>();
    for (List<Position> line : lines) {
      Coordinate[] cs = new Coordinate[line.size()];
      for (int i = 0; i < cs.length; i++) {
        Position p = line.get(i);
        cs[i] =
            switch (crs) {
              case LAMBERT_2008 -> new Coordinate(lineMetres(p.x()), lineMetres(p.y()));
              case WGS84 -> projected(p);
            };
      }
      out.add(CanonicalGrid.FACTORY.createLineString(cs));
    }
    return out;
  }

  private Coordinate toGridForPolygon(Position p) {
    return switch (crs) {
      case LAMBERT_2008 -> new Coordinate(polygonMetres(p.x()), polygonMetres(p.y()));
      case WGS84 -> projected(p);
    };
  }

  private static Coordinate projected(Position p) {
    long[] mm = GridProjection.toGridMm(p.x().doubleValue(), p.y().doubleValue());
    if (mm == null) {
      return new Coordinate(0, 0); // a grid point far outside the extent: out-of-extent
    }
    return new Coordinate(metres(mm[0]), metres(mm[1]));
  }

  /** Whole millimetres to metres as a decimal (no floating division), then the nearest double. */
  static double metres(long mm) {
    return BigDecimal.valueOf(mm, 3).doubleValue();
  }

  /** True when an EPSG:3812 value in metres has at most 3 decimals (trailing zeros aside). */
  static boolean onGrid(BigDecimal metres) {
    return metres.movePointRight(3).stripTrailingZeros().scale() <= 0;
  }

  /**
   * An EPSG:3812 polygon value: the exact grid value, or for a value off the grid a double that is
   * off the grid too, so core reports {@code non-integer-coordinate} at its place in check order
   * even when the nearest double happens to be a grid point.
   */
  private static double polygonMetres(BigDecimal value) {
    double d = value.doubleValue();
    if (onGrid(value) || !Double.isFinite(d) || CanonicalGrid.snap(d) != d) {
      return d;
    }
    return Math.nextUp(d);
  }

  private static double lineMetres(BigDecimal value) {
    return onGrid(value) ? value.doubleValue() : Double.NaN;
  }

  // ---- Output ----

  /** A position in the response CRS from a point in EPSG:3812 metres, or null if unprojectable. */
  @Nullable List<BigDecimal> position(double x, double y) {
    return switch (crs) {
      case LAMBERT_2008 -> List.of(lambert(x), lambert(y));
      case WGS84 -> {
        BigDecimal[] lonLat = GridProjection.fromGrid(x, y);
        yield lonLat == null ? null : List.of(plain(lonLat[0]), plain(lonLat[1]));
      }
    };
  }

  private static BigDecimal lambert(double metres) {
    return plain(BigDecimal.valueOf(metres).setScale(3, RoundingMode.HALF_UP));
  }

  /** Without trailing zeros and without exponent (so Jackson writes it plain). */
  static BigDecimal plain(BigDecimal value) {
    BigDecimal stripped = value.stripTrailingZeros();
    return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
  }

  Dtos.Polygon polygon(Polygon polygon) {
    List<List<List<BigDecimal>>> rings = new ArrayList<>();
    rings.add(ring(polygon.getExteriorRing()));
    for (int i = 0; i < polygon.getNumInteriorRing(); i++) {
      rings.add(ring(polygon.getInteriorRingN(i)));
    }
    return new Dtos.Polygon(rings);
  }

  private List<List<BigDecimal>> ring(LinearRing ring) {
    List<List<BigDecimal>> out = new ArrayList<>();
    for (Coordinate c : ring.getCoordinates()) {
      List<BigDecimal> p = position(c.x, c.y);
      if (p == null) {
        throw new IllegalStateException("a stored vertex cannot be projected: " + c);
      }
      out.add(p);
    }
    return out;
  }

  /**
   * The polygonal overlap as a {@code Polygon} or {@code MultiPolygon} DTO, its rings in the
   * contract's output form: shell counter-clockwise, holes clockwise (RFC 7946), each ring starting
   * at its smallest vertex (x, then y).
   */
  Object overlap(Geometry overlap) {
    if (overlap instanceof Polygon polygon) {
      return polygon(oriented(polygon));
    }
    List<List<List<List<BigDecimal>>>> polygons = new ArrayList<>();
    if (overlap instanceof MultiPolygon multi) {
      for (int i = 0; i < multi.getNumGeometries(); i++) {
        polygons.add(polygon(oriented((Polygon) multi.getGeometryN(i))).coordinates());
      }
    }
    return new Dtos.MultiPolygon(polygons);
  }

  private static Polygon oriented(Polygon polygon) {
    GeometryFactory factory = polygon.getFactory();
    LinearRing[] holes = new LinearRing[polygon.getNumInteriorRing()];
    for (int i = 0; i < holes.length; i++) {
      holes[i] = factory.createLinearRing(oriented(polygon.getInteriorRingN(i), false));
    }
    return factory.createPolygon(
        factory.createLinearRing(oriented(polygon.getExteriorRing(), true)), holes);
  }

  private static Coordinate[] oriented(LinearRing ring, boolean counterClockwise) {
    Coordinate[] closed = ring.getCoordinates().clone();
    if (Orientation.isCCW(closed) != counterClockwise) {
      CoordinateArrays.reverse(closed);
    }
    int n = closed.length - 1;
    int start = 0;
    for (int i = 1; i < n; i++) {
      if (closed[i].compareTo(closed[start]) < 0) {
        start = i;
      }
    }
    Coordinate[] out = new Coordinate[n + 1];
    for (int i = 0; i < n; i++) {
      out[i] = closed[(start + i) % n];
    }
    out[n] = out[0];
    return out;
  }

  Dtos.OverlapConflict conflict(OverlapConflict c) {
    return new Dtos.OverlapConflict(c.parcelId(), overlap(c.overlap()), c.overlapAreaM2());
  }

  List<Dtos.OverlapConflict> conflicts(List<OverlapConflict> conflicts) {
    return conflicts.stream().map(this::conflict).toList();
  }

  Dtos.Parcel parcel(StoredParcel p, List<UUID> childIds) {
    return new Dtos.Parcel(
        p.id(),
        polygon(p.geom()),
        new Dtos.ParcelProperties(
            p.datasetId(),
            p.name(),
            p.description(),
            p.declaredAreaM2(),
            areaM2(p.geom()),
            p.version(),
            p.status().name().toLowerCase(Locale.ROOT),
            p.parentId(),
            List.copyOf(childIds),
            p.createdAt().toString(),
            p.updatedAt().toString()));
  }

  /** Exact planar area in m²: twice the area in mm² over 2,000,000 is a terminating decimal. */
  static BigDecimal areaM2(Polygon polygon) {
    return plain(BigDecimal.valueOf(Area.twiceAreaMm2(polygon)).divide(TWICE_MM2_PER_M2));
  }

  static List<Dtos.SplitReason> splitReasons(List<SplitReason> reasons) {
    return reasons.stream()
        .map(r -> new Dtos.SplitReason(r.code(), r.message(), r.lineIndex(), r.lineReason()))
        .toList();
  }

  private static ApiProblem invalid(String code, String message, @Nullable List<BigDecimal> at) {
    return ApiProblem.invalidGeometry(new Dtos.GeometryReason(code, message, at));
  }
}
