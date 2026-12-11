package be.kristofs.parcels.core.geometry;

import java.util.ArrayList;
import java.util.List;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.Polygon;

/**
 * Checks a set of parcels as a whole, e.g. the pieces of a split plus the neighbours that got
 * boundary points inserted (plus any other active parcels the caller considers). The service writes
 * the set only when the check finds no problem, and rolls everything back otherwise.
 */
public final class ActiveSet {

  private ActiveSet() {}

  /** One problem in the set. */
  public sealed interface Problem permits InvalidMember, OverlappingPair {}

  /**
   * A member is not a valid parcel shape.
   *
   * @param index index of the member in the checked list
   * @param reasons why, from {@link PolygonValidator}
   */
  public record InvalidMember(int index, List<GeometryReason> reasons) implements Problem {
    public InvalidMember {
      reasons = List.copyOf(reasons);
    }
  }

  /**
   * Two members' interiors intersect.
   *
   * @param first index of the first member
   * @param second index of the second member (greater than first)
   * @param overlap the shared interior area (see {@link Overlap#overlapGeometry})
   */
  public record OverlappingPair(int first, int second, Geometry overlap) implements Problem {
    public OverlappingPair {
      overlap = overlap.copy();
    }

    @Override
    public Geometry overlap() {
      return overlap.copy();
    }
  }

  /**
   * Checks that every member is a valid parcel shape under the rules and that no two members'
   * interiors intersect. Returns the problems in a fixed order (invalid members by index, then
   * overlapping pairs by index); empty means the set may be written.
   *
   * @throws IllegalArgumentException when a member is off the grid (members must be canonical)
   */
  public static List<Problem> check(List<Polygon> members, GeometryRules rules) {
    List<Problem> problems = new ArrayList<>();
    for (int i = 0; i < members.size(); i++) {
      Polygon member = members.get(i);
      if (!CanonicalGrid.isOnGrid(member)) {
        throw new IllegalArgumentException("member " + i + " is not on the 1 mm grid");
      }
      if (PolygonValidator.validate(member, rules) instanceof Validation.Invalid invalid) {
        problems.add(new InvalidMember(i, invalid.reasons()));
      }
    }
    for (int i = 0; i < members.size(); i++) {
      for (int j = i + 1; j < members.size(); j++) {
        Polygon a = members.get(i);
        Polygon b = members.get(j);
        if (a.getEnvelopeInternal().intersects(b.getEnvelopeInternal())
            && Overlap.interiorsIntersect(a, b)) {
          problems.add(new OverlappingPair(i, j, Overlap.overlapGeometry(a, b)));
        }
      }
    }
    return problems;
  }
}
