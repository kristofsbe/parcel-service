package be.kristofs.parcels.adapters.persistence;

import java.util.UUID;
import org.locationtech.jts.geom.Geometry;

/**
 * An active parcel whose interior intersects a candidate shape.
 *
 * @param parcelId the existing parcel
 * @param overlap the shared interior area (Polygon or MultiPolygon, SRID 3812). Intersection
 *     vertices need not lie on the 1 mm grid, so the geometry uses a floating precision model; it
 *     is for display, not for storage.
 * @param overlapAreaM2 planar area of {@code overlap} in square metres, computed by PostGIS
 */
public record OverlapConflict(UUID parcelId, Geometry overlap, double overlapAreaM2) {}
