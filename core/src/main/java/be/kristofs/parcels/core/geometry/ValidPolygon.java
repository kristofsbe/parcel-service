package be.kristofs.parcels.core.geometry;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Polygon;

/**
 * A polygon that passed {@link PolygonValidator}: one ring, every position a grid point inside the
 * extent, SRID 3812, counter-clockwise, starting at its lexicographically smallest vertex, no
 * repeated vertices, not all collinear, simple (exact on integer millimetres). Collinear vertices
 * are kept. Minimum area and {@code maxVertices} are checked by {@link PolygonValidator#validate},
 * not by every path that creates one.
 *
 * <p>Only the validator can create one: the constructor needs a {@link PolygonValidator.Proof},
 * which only the validator can make.
 */
public final class ValidPolygon {

  private final List<GridPoint> ring;
  private final Polygon polygon;
  private final long twiceAreaMm2;

  ValidPolygon(PolygonValidator.Proof proof, List<GridPoint> ring, long twiceAreaMm2) {
    Objects.requireNonNull(proof, "only PolygonValidator creates a ValidPolygon");
    this.ring = List.copyOf(ring);
    this.twiceAreaMm2 = twiceAreaMm2;
    this.polygon = toPolygon(this.ring);
  }

  static Polygon toPolygon(List<GridPoint> openRing) {
    Coordinate[] coordinates = new Coordinate[openRing.size() + 1];
    for (int i = 0; i < openRing.size(); i++) {
      coordinates[i] = openRing.get(i).toCoordinate();
    }
    coordinates[openRing.size()] = openRing.get(0).toCoordinate();
    return CanonicalGrid.FACTORY.createPolygon(coordinates);
  }

  /** The polygon (a copy: JTS geometries are mutable). Closed ring, SRID 3812. */
  public Polygon polygon() {
    return (Polygon) polygon.copy();
  }

  /** The ring positions without the closing repeat, in metres (copies). */
  public List<Coordinate> positions() {
    List<Coordinate> out = new ArrayList<>(ring.size());
    for (GridPoint p : ring) {
      out.add(p.toCoordinate());
    }
    return out;
  }

  /** Number of distinct ring positions. */
  public int positionCount() {
    return ring.size();
  }

  /** Twice the planar area in mm², exact. */
  public long twiceAreaMm2() {
    return twiceAreaMm2;
  }

  /** Planar area in EPSG:3812, m². */
  public double areaM2() {
    return Area.toM2(twiceAreaMm2);
  }

  /** The open ring in integer millimetres. */
  List<GridPoint> ring() {
    return ring;
  }

  @Override
  public boolean equals(@Nullable Object other) {
    return other instanceof ValidPolygon that && ring.equals(that.ring);
  }

  @Override
  public int hashCode() {
    return ring.hashCode();
  }

  @Override
  public String toString() {
    return polygon.toText();
  }
}
