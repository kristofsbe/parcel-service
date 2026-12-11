package be.kristofs.parcels.app.api;

import be.kristofs.parcels.app.api.dto.Dtos;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A request that ends in a problem response ({@code application/problem+json}). Thrown by the
 * request readers and controllers, rendered by {@link ProblemHandler}.
 */
final class ApiProblem extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final ProblemType type;
  private final String detail;

  @SuppressWarnings("serial") // never serialized
  private final transient @Nullable List<?> reasons;

  @SuppressWarnings("serial") // never serialized
  private final transient @Nullable List<Dtos.OverlapConflict> conflicts;

  private final @Nullable Long currentVersion;

  private ApiProblem(
      ProblemType type,
      String detail,
      @Nullable List<?> reasons,
      @Nullable List<Dtos.OverlapConflict> conflicts,
      @Nullable Long currentVersion) {
    super(detail, null, false, false);
    this.type = type;
    this.detail = detail;
    this.reasons = reasons == null ? null : List.copyOf(reasons);
    this.conflicts = conflicts == null ? null : List.copyOf(conflicts);
    this.currentVersion = currentVersion;
  }

  static ApiProblem of(ProblemType type, String detail) {
    return new ApiProblem(type, detail, null, null, null);
  }

  static ApiProblem badRequest(String detail) {
    return of(ProblemType.BAD_REQUEST, detail);
  }

  static ApiProblem notFound(String detail) {
    return of(ProblemType.NOT_FOUND, detail);
  }

  static ApiProblem stale(long currentVersion) {
    return new ApiProblem(
        ProblemType.STALE,
        "If-Match does not match the current version " + currentVersion,
        null,
        null,
        currentVersion);
  }

  static ApiProblem invalidGeometry(Dtos.GeometryReason reason) {
    return new ApiProblem(
        ProblemType.INVALID_GEOMETRY, reason.message(), List.of(reason), null, null);
  }

  static ApiProblem invalidSplit(List<Dtos.SplitReason> reasons) {
    return new ApiProblem(ProblemType.INVALID_SPLIT, reasons.get(0).message(), reasons, null, null);
  }

  static ApiProblem overlap(List<Dtos.OverlapConflict> conflicts) {
    return new ApiProblem(
        ProblemType.OVERLAP,
        "the shape overlaps " + conflicts.size() + " active parcel(s)",
        null,
        conflicts,
        null);
  }

  ProblemType type() {
    return type;
  }

  Dtos.Problem body(@Nullable String instance) {
    return new Dtos.Problem(
        type.uri(),
        type.title(),
        type.status(),
        detail,
        instance,
        reasons,
        conflicts,
        currentVersion);
  }
}
