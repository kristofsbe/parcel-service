// Known-good control: lint/check.sh fails if rule 004 flags this file.
package be.kristofs.parcels.core.canary;

import static java.util.Objects.requireNonNull;

import be.kristofs.parcels.core.geometry.CanonicalGrid;
import java.util.*;
import org.jspecify.annotations.Nullable;
import org.locationtech.jts.geom.Polygon;

class Allowed {
  java.util.List<org.locationtech.jts.geom.Polygon> parts = new java.util.ArrayList<>();
  @Nullable Polygon first;
  Object factory = CanonicalGrid.FACTORY;
  Object same = be.kristofs.parcels.core.geometry.CanonicalGrid.FACTORY;

  int size() {
    return requireNonNull(this.parts).size();
  }
}
