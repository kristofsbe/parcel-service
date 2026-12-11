package be.kristofs.parcels.core.geometry;

import org.locationtech.jts.geom.Polygon;

/**
 * A parcel in a set handed to {@link SplitPlanner#splitInSet}: the parcel to split and the parcels
 * that may share its edges.
 *
 * @param id the parcel's id (any stable string, e.g. a UUID)
 * @param polygon its shape, on the grid (EPSG:3812 metres)
 */
public record SetMember(String id, Polygon polygon) {
  public SetMember {
    polygon = (Polygon) polygon.copy();
  }

  @Override
  public Polygon polygon() {
    return (Polygon) polygon.copy();
  }
}
