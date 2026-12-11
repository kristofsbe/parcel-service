package be.kristofs.parcels.app.api;

/** The problem types of the contract ({@code Problem.type}), with their status and title. */
enum ProblemType {
  BAD_REQUEST(400, "bad-request", "Bad request"),
  NOT_FOUND(404, "not-found", "Not found"),
  RETIRED(409, "retired", "Parcel is retired"),
  HAS_CHILDREN(409, "has-children", "Parcel has split pieces"),
  HAS_PARENT(409, "has-parent", "Parcel is a split piece"),
  STALE(412, "stale", "Changed by someone else"),
  PRECONDITION_REQUIRED(428, "precondition-required", "If-Match required"),
  INVALID_GEOMETRY(422, "invalid-geometry", "Invalid geometry"),
  OVERLAP(422, "overlap", "Overlaps other parcels"),
  INVALID_SPLIT(422, "invalid-split", "Invalid split");

  private static final String PREFIX = "urn:parcel-service:problem:";

  private final int status;
  private final String uri;
  private final String title;

  ProblemType(int status, String slug, String title) {
    this.status = status;
    this.uri = PREFIX + slug;
    this.title = title;
  }

  int status() {
    return status;
  }

  String uri() {
    return uri;
  }

  String title() {
    return title;
  }
}
