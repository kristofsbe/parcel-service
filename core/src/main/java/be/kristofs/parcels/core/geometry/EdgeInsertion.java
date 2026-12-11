package be.kristofs.parcels.core.geometry;

import org.locationtech.jts.geom.Coordinate;

/**
 * A grid point a split inserted into one segment of the parent's boundary. The caller inserts the
 * same point into every neighbour sharing that segment ({@link Topology#insert}).
 *
 * @param segStart start of the original parent segment (counter-clockwise ring order)
 * @param segEnd end of the original parent segment
 * @param inserted the inserted grid point; its 1 mm pixel touches the segment
 */
public record EdgeInsertion(Coordinate segStart, Coordinate segEnd, Coordinate inserted) {

  public EdgeInsertion {
    segStart = new Coordinate(segStart.x, segStart.y);
    segEnd = new Coordinate(segEnd.x, segEnd.y);
    inserted = new Coordinate(inserted.x, inserted.y);
  }

  @Override
  public Coordinate segStart() {
    return new Coordinate(segStart.x, segStart.y);
  }

  @Override
  public Coordinate segEnd() {
    return new Coordinate(segEnd.x, segEnd.y);
  }

  @Override
  public Coordinate inserted() {
    return new Coordinate(inserted.x, inserted.y);
  }
}
