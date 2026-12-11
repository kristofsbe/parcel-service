package be.kristofs.parcels.core.geometry;

import java.util.ArrayList;
import java.util.List;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryCollection;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.operation.overlayng.OverlayNG;

/**
 * Overlap between parcels: the interiors intersect. Shared edges and shared vertices are allowed;
 * containment and equality count as overlap (which {@code overlaps} alone would miss).
 */
public final class Overlap {

  private Overlap() {}

  /**
   * True when the interiors intersect: {@code intersects(a, b) && !touches(a, b)}.
   *
   * <p>For polygons on the grid the test runs on integer millimetres, where JTS predicates are
   * exact. In metres a vertex that lies exactly on a neighbour's edge (a T-junction) is usually a
   * hair off it in IEEE doubles, which can look like a sliver overlap.
   */
  public static boolean interiorsIntersect(Polygon a, Polygon b) {
    if (CanonicalGrid.isOnGrid(a) && CanonicalGrid.isOnGrid(b)) {
      return Cutter.interiorsIntersect(toMm(a), toMm(b));
    }
    return a.intersects(b) && !a.touches(b);
  }

  private static Polygon toMm(Polygon p) {
    Polygon copy = (Polygon) p.copy();
    copy.apply(
        (org.locationtech.jts.geom.CoordinateFilter)
            c -> {
              c.x = Math.round(c.x * CanonicalGrid.SCALE);
              c.y = Math.round(c.y * CanonicalGrid.SCALE);
            });
    copy.geometryChanged();
    return copy;
  }

  /**
   * The shared interior area: the polygonal part of the intersection, computed with OverlayNG on
   * the canonical 1 mm precision model. Lines and points where the polygons only touch are dropped.
   * Returns a Polygon or MultiPolygon on the grid (SRID 3812); empty when nothing of positive area
   * is left on the grid.
   */
  public static Geometry overlapGeometry(Polygon a, Polygon b) {
    Geometry intersection =
        OverlayNG.overlay(a, b, OverlayNG.INTERSECTION, CanonicalGrid.PRECISION);
    List<Polygon> parts = new ArrayList<>();
    collectPolygons(intersection, parts);
    if (parts.size() == 1) {
      return parts.get(0);
    }
    if (parts.isEmpty()) {
      return CanonicalGrid.FACTORY.createPolygon();
    }
    return CanonicalGrid.FACTORY.createMultiPolygon(parts.toArray(Polygon[]::new));
  }

  private static void collectPolygons(Geometry geometry, List<Polygon> out) {
    if (geometry instanceof Polygon p) {
      if (!p.isEmpty()) {
        out.add((Polygon) CanonicalGrid.FACTORY.createGeometry(p));
      }
      return;
    }
    if (geometry instanceof GeometryCollection collection) {
      for (int i = 0; i < collection.getNumGeometries(); i++) {
        collectPolygons(collection.getGeometryN(i), out);
      }
    }
  }
}
