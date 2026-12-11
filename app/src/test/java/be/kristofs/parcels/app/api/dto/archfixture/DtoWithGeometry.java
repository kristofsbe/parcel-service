package be.kristofs.parcels.app.api.dto.archfixture;

import org.locationtech.jts.geom.Polygon;

/**
 * Known-bad fixture for {@code ArchitectureCanaryTest}: a response DTO that carries a JTS geometry.
 * Lives in test sources only, so the production rule never sees it.
 *
 * @param shape a JTS polygon, which the API must never expose
 */
public record DtoWithGeometry(Polygon shape) {}
