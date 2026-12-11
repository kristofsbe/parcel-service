package be.kristofs.parcels.adapters.persistence;

import be.kristofs.parcels.core.parcel.ParcelStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.locationtech.jts.geom.Polygon;

/**
 * A parcel as stored, detached from JPA. {@code geom} is rebuilt with {@code CanonicalGrid.FACTORY}
 * (fixed 1 mm precision, SRID 3812), so it is safe to use in overlay operations.
 */
public record StoredParcel(
    UUID id,
    UUID datasetId,
    String name,
    @Nullable String description,
    @Nullable BigDecimal declaredAreaM2,
    Polygon geom,
    long version,
    ParcelStatus status,
    @Nullable UUID parentId,
    Instant createdAt,
    Instant updatedAt) {}
