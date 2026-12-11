package be.kristofs.parcels.app.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Response bodies of the contract ({@code contracts/openapi.yaml}) as records, serialized by
 * Jackson 3. Only JSON-shaped types: no JPA entities, no JTS geometries. Positions are {@code [x,
 * y]} decimals in the response CRS.
 */
public final class Dtos {

  private Dtos() {}

  /** {@code Rules}. */
  public record Rules(
      String fixturesVersion,
      Extent extent,
      Grid grid,
      String areaCrs,
      BigDecimal minAreaM2,
      int maxVertices) {}

  /** Allowed area in EPSG:3812 metres, inclusive. */
  public record Extent(BigDecimal minX, BigDecimal minY, BigDecimal maxX, BigDecimal maxY) {}

  public record Grid(String crs, BigDecimal resolutionM) {}

  /** {@code Dataset}. */
  public record Dataset(UUID id, String name, String createdAt) {}

  /** {@code Polygon} (one ring) or {@code OverlapPolygon} (a ring, then holes). */
  public record Polygon(String type, List<List<List<BigDecimal>>> coordinates) {
    public Polygon(List<List<List<BigDecimal>>> coordinates) {
      this("Polygon", coordinates);
    }
  }

  /** {@code OverlapMultiPolygon}. */
  public record MultiPolygon(String type, List<List<List<List<BigDecimal>>>> coordinates) {
    public MultiPolygon(List<List<List<List<BigDecimal>>>> coordinates) {
      this("MultiPolygon", coordinates);
    }
  }

  /** {@code Parcel}: a GeoJSON Feature. */
  public record Parcel(String type, UUID id, Polygon geometry, ParcelProperties properties) {
    public Parcel(UUID id, Polygon geometry, ParcelProperties properties) {
      this("Feature", id, geometry, properties);
    }
  }

  /** {@code ParcelProperties}: every field is always present, nullable ones as null. */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record ParcelProperties(
      UUID datasetId,
      String name,
      @Nullable String description,
      @Nullable BigDecimal declaredAreaM2,
      BigDecimal areaM2,
      long version,
      String status,
      @Nullable UUID parentId,
      List<UUID> childIds,
      String createdAt,
      String updatedAt) {}

  /** {@code ParcelCollection}. */
  public record ParcelCollection(String type, List<Parcel> features) {
    public ParcelCollection(List<Parcel> features) {
      this("FeatureCollection", features);
    }
  }

  /** {@code SplitResult}. */
  public record SplitResult(Parcel parent, List<Parcel> pieces, List<Parcel> updatedNeighbours) {}

  /** {@code GeometryReason}; {@code position} is left out when there is none. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record GeometryReason(String code, String message, @Nullable List<BigDecimal> position) {}

  /** {@code SplitReason}; {@code lineIndex} and {@code lineReason} are always present. */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record SplitReason(
      String code, String message, @Nullable Integer lineIndex, @Nullable String lineReason) {}

  /** {@code OverlapConflict}; {@code overlap} is a {@link Polygon} or {@link MultiPolygon}. */
  public record OverlapConflict(UUID parcelId, Object overlap, double overlapAreaM2) {}

  /**
   * {@code Problem} and its extensions (RFC 9457). Fields that a problem type does not use are left
   * out.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Problem(
      String type,
      String title,
      int status,
      @Nullable String detail,
      @Nullable String instance,
      @Nullable List<?> reasons,
      @Nullable List<OverlapConflict> conflicts,
      @Nullable Long currentVersion) {}
}
