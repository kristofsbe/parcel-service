package be.kristofs.parcels.core.geometry;

import java.util.List;

/** Result of {@link PolygonValidator}: a valid polygon or the reasons it is not. */
public sealed interface Validation permits Validation.Valid, Validation.Invalid {

  /** The input is a valid parcel shape once snapped. */
  record Valid(ValidPolygon polygon) implements Validation {}

  /** The input is not a valid parcel shape; at least one reason, in a fixed order. */
  record Invalid(List<GeometryReason> reasons) implements Validation {
    public Invalid {
      reasons = List.copyOf(reasons);
      if (reasons.isEmpty()) {
        throw new IllegalArgumentException("Invalid needs at least one reason");
      }
    }
  }
}
