package be.kristofs.parcels.app.service;

import be.kristofs.parcels.adapters.persistence.LockedDataset;
import be.kristofs.parcels.adapters.persistence.OverlapConflict;
import be.kristofs.parcels.adapters.persistence.OverlapQuery;
import be.kristofs.parcels.adapters.persistence.ParcelFields;
import be.kristofs.parcels.adapters.persistence.ParcelStore;
import be.kristofs.parcels.adapters.persistence.StoredParcel;
import be.kristofs.parcels.core.geometry.ActiveSet;
import be.kristofs.parcels.core.geometry.Area;
import be.kristofs.parcels.core.geometry.GeometryRules;
import be.kristofs.parcels.core.geometry.PolygonValidator;
import be.kristofs.parcels.core.geometry.SetMember;
import be.kristofs.parcels.core.geometry.SplitOutcome;
import be.kristofs.parcels.core.geometry.SplitPlanner;
import be.kristofs.parcels.core.geometry.SplitReason;
import be.kristofs.parcels.core.geometry.Validation;
import be.kristofs.parcels.core.parcel.ParcelStatus;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Polygon;
import org.springframework.stereotype.Service;

/**
 * Applies a split plan as one unit of work under the dataset lock (ADR-010):
 *
 * <ol>
 *   <li>load the parent (not found), compare its version with {@code If-Match} (412 if stale), and
 *       refuse retired parents (409);
 *   <li>query nearby active parcels; the neighbour candidates are those whose envelope meets the
 *       parent's envelope grown by 1 mm ({@link #neighbourCandidates});
 *   <li>{@link SplitPlanner#planInSet} with the parent and the candidates;
 *   <li>retire the parent (version + 1), insert the pieces ({@code parentId}, "name 1..n" in core's
 *       piece order), update the neighbours that got vertices (version + 1);
 *   <li>check the written state: no overlap with any active parcel of the dataset through the
 *       database ({@link OverlapQuery} on {@code geom_mm}), and {@link ActiveSet#check} on pieces
 *       and candidates.
 * </ol>
 *
 * <p>A refusal after the first write throws inside the transaction, so parent, pieces and
 * neighbours roll back together; the deferred overlap trigger checks the final state again at
 * commit.
 */
@Service
public class ParcelSplitService {

  /** Envelope margin for neighbour candidates: more than a snapped vertex can move (0.5 mm). */
  private static final double CANDIDATE_MARGIN_M = 0.001;

  private final DatasetTransactions transactions;
  private final OverlapQuery overlapQuery;
  private final ParcelStore store;

  ParcelSplitService(
      DatasetTransactions transactions, OverlapQuery overlapQuery, ParcelStore store) {
    this.transactions = transactions;
    this.overlapQuery = overlapQuery;
    this.store = store;
  }

  /**
   * Splits the active parcel {@code parcelId} along {@code lines}: polylines in EPSG:3812 metres,
   * on the grid (a coordinate that is not a grid point, e.g. NaN, is refused by core as {@code
   * non-integer-coordinate}).
   */
  public WriteOutcome.OfSplit split(
      UUID datasetId,
      UUID parcelId,
      long expectedVersion,
      List<List<Coordinate>> lines,
      GeometryRules rules) {
    try {
      return transactions.<WriteOutcome.OfSplit>inDatasetLock(
          datasetId, dataset -> plan(dataset, parcelId, expectedVersion, lines, rules));
    } catch (RolledBack rolledBack) {
      return rolledBack.outcome;
    }
  }

  private WriteOutcome.OfSplit plan(
      LockedDataset dataset,
      UUID parcelId,
      long expectedVersion,
      List<List<Coordinate>> lines,
      GeometryRules rules) {
    Optional<StoredParcel> found = store.find(dataset.datasetId(), parcelId);
    if (found.isEmpty()) {
      return new WriteOutcome.NotFound();
    }
    StoredParcel parent = found.get();
    if (parent.version() != expectedVersion) {
      return new WriteOutcome.Stale(parcelId, parent.version());
    }
    if (parent.status() != ParcelStatus.ACTIVE) {
      return new WriteOutcome.Retired(parcelId);
    }

    List<StoredParcel> candidates =
        neighbourCandidates(
            parent, store.findActiveInBounds(dataset.datasetId(), searchBounds(parent)));
    List<SetMember> members = new ArrayList<>();
    members.add(new SetMember(parent.id().toString(), parent.geom()));
    candidates.forEach(c -> members.add(new SetMember(c.id().toString(), c.geom())));

    return switch (SplitPlanner.planInSet(members, parent.id().toString(), lines, rules)) {
      case SplitOutcome.Rejected rejected -> new WriteOutcome.SplitRefused(rejected.reasons());
      case SplitOutcome.Split split -> write(dataset, parent, candidates, split, rules);
    };
  }

  private WriteOutcome.OfSplit write(
      LockedDataset dataset,
      StoredParcel parent,
      List<StoredParcel> candidates,
      SplitOutcome.Split split,
      GeometryRules rules) {
    // Contract step 4: within the fixtures' tolerance of the stored parent area.
    long stored = Area.twiceAreaMm2(parent.geom());
    long withInserted = split.parent().twiceAreaMm2();
    if (Math.abs((double) withInserted - stored)
        > SplitPlanner.areaChangeBoundDoubledMm2(split.boundaryInsertions())) {
      return snapInvalid("the pieces' area differs from the parent's by more than the tolerance");
    }

    // Writes. From here on every refusal throws, so everything rolls back.
    StoredParcel retired = store.retire(dataset, parent.id());
    List<StoredParcel> pieces = new ArrayList<>();
    for (int i = 0; i < split.pieces().size(); i++) {
      ParcelFields fields =
          new ParcelFields(
              split.pieces().get(i).polygon(), parent.name() + " " + (i + 1), null, null);
      pieces.add(store.insert(dataset, UUID.randomUUID(), fields, parent.id()));
    }

    Map<String, StoredParcel> byId = new HashMap<>();
    candidates.forEach(c -> byId.put(c.id().toString(), c));
    List<Polygon> finalSet = new ArrayList<>();
    pieces.forEach(p -> finalSet.add(p.geom()));
    List<StoredParcel> updated = new ArrayList<>();
    for (SplitOutcome.NeighbourUpdate n : split.neighbours()) {
      StoredParcel before = byId.get(n.id());
      if (before == null) {
        throw new IllegalStateException("core returned an unknown neighbour " + n.id());
      }
      if (!n.changed()) {
        finalSet.add(before.geom());
        continue;
      }
      Polygon canonical =
          switch (PolygonValidator.validate(n.polygon(), rules)) {
            case Validation.Valid valid -> valid.polygon().polygon();
            case Validation.Invalid invalid ->
                throw new RolledBack(
                    snapInvalid(
                        "neighbour " + n.id() + " would not be valid: " + invalid.reasons()));
          };
      StoredParcel saved =
          store.update(
              dataset,
              before.id(),
              new ParcelFields(
                  canonical, before.name(), before.description(), before.declaredAreaM2()));
      updated.add(saved);
      finalSet.add(saved.geom());
    }

    // Final checks on the written state: the database over every active parcel of the dataset,
    // core over the pieces and the candidates.
    List<StoredParcel> written = new ArrayList<>(pieces);
    written.addAll(updated);
    List<UUID> writtenIds = written.stream().map(StoredParcel::id).toList();
    Map<UUID, OverlapConflict> conflicts = new LinkedHashMap<>();
    for (StoredParcel p : written) {
      for (OverlapConflict c : overlapQuery.conflicts(dataset.datasetId(), p.geom(), writtenIds)) {
        conflicts.putIfAbsent(c.parcelId(), c);
      }
    }
    if (!conflicts.isEmpty()) {
      List<OverlapConflict> sorted = new ArrayList<>(conflicts.values());
      sorted.sort(Comparator.comparing(c -> c.parcelId().toString()));
      throw new RolledBack(new WriteOutcome.Overlap(sorted));
    }
    List<ActiveSet.Problem> problems = ActiveSet.check(finalSet, rules);
    if (!problems.isEmpty()) {
      throw new RolledBack(snapInvalid("the resulting parcels are not a valid set: " + problems));
    }

    updated.sort(Comparator.comparing(p -> p.id().toString()));
    return new WriteOutcome.SplitApplied(retired, pieces, updated);
  }

  private static Envelope searchBounds(StoredParcel parent) {
    Envelope bounds = parent.geom().getEnvelopeInternal();
    bounds.expandBy(CANDIDATE_MARGIN_M);
    return bounds;
  }

  /**
   * Active parcels other than the parent whose envelope meets the parent's envelope grown by 1 mm.
   * Nothing else can take part in the split: a neighbour gets a vertex only where one of its edges
   * contains a point of the parent's boundary, which lies inside the parent's envelope; and every
   * piece lies within one snap (half a millimetre per axis) of the parent, so a parcel whose
   * interior meets a piece meets the grown envelope. The database check after the writes covers
   * every active parcel of the dataset regardless.
   */
  static List<StoredParcel> neighbourCandidates(StoredParcel parent, List<StoredParcel> active) {
    Envelope grown = searchBounds(parent);
    List<StoredParcel> out = new ArrayList<>();
    for (StoredParcel p : active) {
      if (!p.id().equals(parent.id()) && grown.intersects(p.geom().getEnvelopeInternal())) {
        out.add(p);
      }
    }
    return out;
  }

  private static WriteOutcome.SplitRefused snapInvalid(String message) {
    return new WriteOutcome.SplitRefused(
        List.of(new SplitReason(SplitReason.CUT_SNAP_INVALID, message, null, null)));
  }

  /** Carries a refusal out of the transaction, so that everything written so far rolls back. */
  private static final class RolledBack extends RuntimeException {
    private static final long serialVersionUID = 1L;

    @SuppressWarnings("serial") // never serialized: caught in split()
    private final transient WriteOutcome.OfSplit outcome;

    RolledBack(WriteOutcome.OfSplit outcome) {
      super(null, null, false, false);
      this.outcome = outcome;
    }
  }
}
