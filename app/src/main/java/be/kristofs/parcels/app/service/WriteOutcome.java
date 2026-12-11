package be.kristofs.parcels.app.service;

import be.kristofs.parcels.adapters.persistence.OverlapConflict;
import be.kristofs.parcels.adapters.persistence.StoredParcel;
import be.kristofs.parcels.core.geometry.SplitReason;
import java.util.List;
import java.util.UUID;

/**
 * Results of the parcel writes. Each operation returns its own sealed subset, so a caller's {@code
 * switch} is checked for completeness by the compiler. Only {@link Saved}, {@link Deleted} and
 * {@link SplitApplied} changed anything; every other outcome wrote nothing.
 */
public sealed interface WriteOutcome {

  /** Outcomes of {@code create}. */
  sealed interface OfCreate extends WriteOutcome permits Saved, Overlap, NotFound {}

  /** Outcomes of {@code replace}. */
  sealed interface OfReplace extends WriteOutcome
      permits Saved, Overlap, Stale, NotFound, Retired {}

  /** Outcomes of {@code delete}. */
  sealed interface OfDelete extends WriteOutcome
      permits Deleted, Stale, NotFound, Retired, HasChildren, HasParent {}

  /** Outcomes of {@code split}. */
  sealed interface OfSplit extends WriteOutcome
      permits SplitApplied, SplitRefused, Overlap, Stale, NotFound, Retired {}

  /** Written; {@code parcel} is the stored state with its new version. */
  record Saved(StoredParcel parcel) implements OfCreate, OfReplace {}

  record Deleted(UUID parcelId) implements OfDelete {}

  /**
   * The split is stored.
   *
   * @param parent the parent, now retired, with its new version
   * @param pieces the new active parcels, in core's piece order (named "parent name 1..n")
   * @param updatedNeighbours active parcels that got cut points as vertices, ordered by id
   */
  record SplitApplied(
      StoredParcel parent, List<StoredParcel> pieces, List<StoredParcel> updatedNeighbours)
      implements OfSplit {
    public SplitApplied {
      pieces = List.copyOf(pieces);
      updatedNeighbours = List.copyOf(updatedNeighbours);
    }
  }

  /** The split plan is refused by the geometry rules (one reason); nothing was written. */
  record SplitRefused(List<SplitReason> reasons) implements OfSplit {
    public SplitRefused {
      reasons = List.copyOf(reasons);
    }
  }

  /** The shape overlaps these active parcels (ordered by id); nothing was written. */
  record Overlap(List<OverlapConflict> conflicts) implements OfCreate, OfReplace, OfSplit {
    public Overlap {
      conflicts = List.copyOf(conflicts);
    }
  }

  /** {@code expectedVersion} is not the current version: changed by someone else. */
  record Stale(UUID parcelId, long currentVersion) implements OfReplace, OfDelete, OfSplit {}

  /** The dataset does not exist, or the parcel does not exist in it. */
  record NotFound() implements OfCreate, OfReplace, OfDelete, OfSplit {}

  /** The parcel was retired by a split and can no longer change. */
  record Retired(UUID parcelId) implements OfReplace, OfDelete, OfSplit {}

  /** The parcel has split pieces (lineage would break). */
  record HasChildren(UUID parcelId, List<UUID> childIds) implements OfDelete {
    public HasChildren {
      childIds = List.copyOf(childIds);
    }
  }

  /** The parcel is a split piece (lineage would break). */
  record HasParent(UUID parcelId, UUID parentId) implements OfDelete {}
}
