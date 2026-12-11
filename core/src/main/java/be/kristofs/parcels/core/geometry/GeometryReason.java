package be.kristofs.parcels.core.geometry;

import org.jspecify.annotations.Nullable;
import org.locationtech.jts.geom.Coordinate;

/**
 * Why a polygon is not a valid parcel shape. Codes are parcel-editor's fixture codes (v0.1.2,
 * {@code grid.json} {@code reasonCodes}) plus two server-only rules.
 *
 * @param code stable machine code, one of the constants below
 * @param message short English explanation
 * @param position a position near the problem, EPSG:3812 metres, or null
 */
public record GeometryReason(String code, String message, @Nullable Coordinate position) {

  // Parse (GeoJSON shape that reaches the domain).
  public static final String GEOJSON_INVALID = "geojson-invalid";
  public static final String NOT_CLOSED = "not-closed";
  public static final String HOLES_NOT_SUPPORTED = "holes-not-supported";

  // Validate, in grid.json checkOrder.
  public static final String NON_INTEGER_COORDINATE = "non-integer-coordinate";
  public static final String OUT_OF_EXTENT = "out-of-extent";
  public static final String TOO_FEW_VERTICES = "too-few-vertices";
  public static final String DUPLICATE_VERTEX = "duplicate-vertex";
  public static final String ZERO_AREA = "zero-area";
  public static final String SELF_INTERSECTION = "self-intersection";

  // Server-only rules for a stored parcel (not part of the fixtures' validate).
  public static final String TOO_MANY_POSITIONS = "too-many-positions";
  public static final String BELOW_MINIMUM_AREA = "below-minimum-area";

  public GeometryReason {
    position = position == null ? null : new Coordinate(position.x, position.y);
  }

  /** The position as a fresh copy (JTS coordinates are mutable). */
  @Override
  public @Nullable Coordinate position() {
    return position == null ? null : new Coordinate(position.x, position.y);
  }
}
