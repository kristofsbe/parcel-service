package be.kristofs.parcels.core.geometry;

import org.jspecify.annotations.Nullable;

/**
 * Why a cut, split plan or split in a parcel set is refused. Codes are parcel-editor's fixture
 * codes (v0.1.2, {@code grid.json} {@code reasonCodes}) plus {@code cut-self-intersects} for
 * polylines (contract v0.4.0); one reason, the first failing check in {@code checkOrder}.
 *
 * @param code stable machine code, one of the constants below
 * @param message short English explanation
 * @param lineIndex index into the plan's lines when one line is the cause, else null
 * @param lineReason the cut code of that line on its own ({@code plan-line-invalid}), else null
 */
public record SplitReason(
    String code, String message, @Nullable Integer lineIndex, @Nullable String lineReason) {

  // Cut, in checkOrder.
  public static final String NON_INTEGER_COORDINATE = "non-integer-coordinate";
  public static final String OUT_OF_EXTENT = "out-of-extent";
  public static final String CUT_DEGENERATE_LINE = "cut-degenerate-line";
  public static final String CUT_SELF_INTERSECTS = "cut-self-intersects";
  public static final String CUT_ENDPOINT_INSIDE = "cut-endpoint-inside";
  public static final String CUT_ALONG_EDGE = "cut-along-edge";
  public static final String CUT_MISSES_PARCEL = "cut-misses-parcel";
  public static final String CUT_MORE_THAN_TWO_PIECES = "cut-more-than-two-pieces";
  public static final String CUT_SNAP_INVALID = "cut-snap-invalid";
  public static final String PIECE_BELOW_MINIMUM_AREA = "piece-below-minimum-area";

  // Split plan.
  public static final String PLAN_EMPTY = "plan-empty";
  public static final String PLAN_LINE_INVALID = "plan-line-invalid";
  public static final String PLAN_DUPLICATE_LINE = "plan-duplicate-line";

  // Parcel set.
  public static final String DUPLICATE_PARCEL_ID = "duplicate-parcel-id";
  public static final String UNKNOWN_PARCEL = "unknown-parcel";
  public static final String SET_OVERLAP = "set-overlap";

  static SplitReason of(String code, String message) {
    return new SplitReason(code, message, null, null);
  }
}
