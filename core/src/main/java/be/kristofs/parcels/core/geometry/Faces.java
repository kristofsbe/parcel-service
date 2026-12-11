package be.kristofs.parcels.core.geometry;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Bounded faces of a planar graph on grid points (edges meet only at shared endpoints). */
final class Faces {

  private Faces() {}

  private record Directed(GridPoint from, GridPoint to) {}

  /**
   * The bounded faces: counter-clockwise rings rotated to their lexicographically smallest vertex,
   * sorted vertex by vertex. Each face keeps its interior on the left of every edge.
   */
  static List<List<GridPoint>> bounded(Map<GridPoint, List<GridPoint>> adjacency) {
    Map<GridPoint, Map<GridPoint, Integer>> position = new HashMap<>();
    for (Map.Entry<GridPoint, List<GridPoint>> e : adjacency.entrySet()) {
      GridPoint v = e.getKey();
      List<GridPoint> around = e.getValue();
      around.sort(byAngleAround(v));
      Map<GridPoint, Integer> index = new HashMap<>();
      for (int i = 0; i < around.size(); i++) {
        index.put(around.get(i), i);
      }
      position.put(v, index);
    }
    Set<Directed> visited = new HashSet<>();
    List<List<GridPoint>> faces = new ArrayList<>();
    for (Map.Entry<GridPoint, List<GridPoint>> e : adjacency.entrySet()) {
      for (GridPoint to : e.getValue()) {
        Directed start = new Directed(e.getKey(), to);
        if (visited.contains(start)) {
          continue;
        }
        List<GridPoint> face = new ArrayList<>();
        Directed current = start;
        do {
          visited.add(current);
          face.add(current.from());
          GridPoint w = current.to();
          List<GridPoint> around = adjacency.get(w);
          Map<GridPoint, Integer> index = position.get(w);
          Integer back = index == null ? null : index.get(current.from());
          if (around == null || back == null) {
            throw new IllegalStateException("broken adjacency at " + w);
          }
          // Next edge clockwise from the way back keeps the face on the left.
          GridPoint next = around.get((back - 1 + around.size()) % around.size());
          current = new Directed(w, next);
        } while (!current.equals(start));
        if (Exact.twiceSignedArea(face) > 0) {
          faces.add(Exact.rotateToSmallest(face));
        }
      }
    }
    faces.sort(Exact::compareRings);
    return faces;
  }

  /** Counter-clockwise order of directions from v, starting at the positive x axis. */
  private static Comparator<GridPoint> byAngleAround(GridPoint v) {
    return (a, b) -> {
      long ax = a.x() - v.x();
      long ay = a.y() - v.y();
      long bx = b.x() - v.x();
      long by = b.y() - v.y();
      int ha = (ay > 0 || (ay == 0 && ax > 0)) ? 0 : 1;
      int hb = (by > 0 || (by == 0 && bx > 0)) ? 0 : 1;
      if (ha != hb) {
        return Integer.compare(ha, hb);
      }
      return -Long.signum(Exact.cross(ax, ay, bx, by));
    };
  }
}
