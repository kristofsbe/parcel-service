package be.kristofs.parcels.core.geometry;

import java.util.ArrayList;
import java.util.List;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Polygon;

/** Result of {@link SplitPlanner}. */
public sealed interface SplitOutcome permits SplitOutcome.Split, SplitOutcome.Rejected {

  /**
   * The cut or plan is accepted.
   *
   * @param pieces the pieces in canonical form, sorted vertex by vertex (lexicographic)
   * @param parent the parent with every vertex the operation inserted into its boundary (snapped
   *     cut points and vertices copied from partly shared neighbour edges); the pieces' areas sum
   *     exactly to its area
   * @param inserted grid points the cuts added, sorted by x then y: snapped boundary points and
   *     crossings of plan lines (vertices copied from neighbours are not listed)
   * @param boundaryInsertions per original parent edge, the snapped points inserted into it
   * @param neighbours the other parcels of the set, in input order, with the points inserted
   */
  record Split(
      List<ValidPolygon> pieces,
      ValidPolygon parent,
      List<Coordinate> inserted,
      List<EdgeInsertion> boundaryInsertions,
      List<NeighbourUpdate> neighbours)
      implements SplitOutcome {
    public Split {
      pieces = List.copyOf(pieces);
      List<Coordinate> copies = new ArrayList<>();
      inserted.forEach(c -> copies.add(new Coordinate(c.x, c.y)));
      inserted = List.copyOf(copies);
      boundaryInsertions = List.copyOf(boundaryInsertions);
      neighbours = List.copyOf(neighbours);
    }

    @Override
    public List<Coordinate> inserted() {
      List<Coordinate> copies = new ArrayList<>();
      inserted.forEach(c -> copies.add(new Coordinate(c.x, c.y)));
      return copies;
    }
  }

  /**
   * The operation is refused: exactly one reason, the first failing check in checkOrder (a list to
   * match the contract's {@code reasons} array).
   */
  record Rejected(List<SplitReason> reasons) implements SplitOutcome {
    public Rejected {
      reasons = List.copyOf(reasons);
      if (reasons.isEmpty()) {
        throw new IllegalArgumentException("Rejected needs a reason");
      }
    }

    /** The reason (the first failing check). */
    public SplitReason reason() {
      return reasons.get(0);
    }
  }

  /**
   * A parcel of the set other than the one being split.
   *
   * @param id the parcel's id as given
   * @param polygon its shape after the operation (same start and direction as given)
   * @param changed whether the operation inserted a vertex into it
   */
  record NeighbourUpdate(String id, Polygon polygon, boolean changed) {
    public NeighbourUpdate {
      polygon = (Polygon) polygon.copy();
    }

    @Override
    public Polygon polygon() {
      return (Polygon) polygon.copy();
    }
  }
}
