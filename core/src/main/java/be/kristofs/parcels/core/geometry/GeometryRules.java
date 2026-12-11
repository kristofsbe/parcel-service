package be.kristofs.parcels.core.geometry;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Geometry rules a parcel and every split piece must meet.
 *
 * @param minAreaM2 smallest allowed planar area in EPSG:3812, in m² (inclusive)
 * @param maxVertices largest allowed number of distinct ring positions (after snapping)
 */
public record GeometryRules(double minAreaM2, int maxVertices) {

  /** Defaults until parcel-editor's shared fixtures publish theirs: 1 m², 1000 positions. */
  public static final GeometryRules DEFAULT = new GeometryRules(1.0, 1000);

  public GeometryRules {
    if (!Double.isFinite(minAreaM2) || minAreaM2 < 0) {
      throw new IllegalArgumentException("minAreaM2 must be finite and >= 0: " + minAreaM2);
    }
    if (maxVertices < 3) {
      throw new IllegalArgumentException("maxVertices must be >= 3: " + maxVertices);
    }
  }

  /**
   * The minimum area as twice the area in mm², rounded up, so that {@code twiceAreaMm2 >=
   * minTwiceAreaMm2()} is the exact form of {@code area >= minAreaM2}.
   */
  public long minTwiceAreaMm2() {
    return new BigDecimal(Double.toString(minAreaM2))
        .multiply(BigDecimal.valueOf(2_000_000))
        .setScale(0, RoundingMode.CEILING)
        .longValueExact();
  }
}
