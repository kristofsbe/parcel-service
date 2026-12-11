package be.kristofs.parcels.adapters.persistence;

import java.math.BigDecimal;
import org.jspecify.annotations.Nullable;
import org.locationtech.jts.geom.Polygon;

/**
 * The writable part of a parcel. The caller has validated {@code geom}: one ring, on the 1 mm grid,
 * SRID 3812, valid, large enough.
 */
public record ParcelFields(
    Polygon geom, String name, @Nullable String description, @Nullable BigDecimal declaredAreaM2) {}
