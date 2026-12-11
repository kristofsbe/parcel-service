package be.kristofs.parcels.app.service;

import be.kristofs.parcels.adapters.persistence.OverlapConflict;
import be.kristofs.parcels.adapters.persistence.OverlapQuery;
import be.kristofs.parcels.adapters.persistence.ParcelFields;
import be.kristofs.parcels.adapters.persistence.ParcelStore;
import be.kristofs.parcels.adapters.persistence.StoredParcel;
import be.kristofs.parcels.core.parcel.ParcelStatus;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.locationtech.jts.geom.Polygon;
import org.springframework.stereotype.Service;

/**
 * Create, replace and delete parcels. Each call is one transaction: dataset advisory lock first,
 * then the checks (existence, version, overlap), then the write.
 *
 * <p><b>The caller validates the geometry</b>: {@code geom} must already be a valid one-ring
 * polygon on the 1 mm grid with SRID 3812 and at least the minimum area (core's validator, wired in
 * by the API layer). This service only enforces the rules that need the database: existence,
 * version and no overlap with other active parcels.
 */
@Service
public class ParcelWriteService {

  private final DatasetTransactions transactions;
  private final OverlapQuery overlapQuery;
  private final ParcelStore store;

  ParcelWriteService(
      DatasetTransactions transactions, OverlapQuery overlapQuery, ParcelStore store) {
    this.transactions = transactions;
    this.overlapQuery = overlapQuery;
    this.store = store;
  }

  /** Creates an active parcel with a new id and version 1. */
  public WriteOutcome.OfCreate create(
      UUID datasetId,
      Polygon geom,
      String name,
      @Nullable String description,
      @Nullable BigDecimal declaredAreaM2) {
    ParcelFields fields = new ParcelFields(geom, name, description, declaredAreaM2);
    return transactions.<WriteOutcome.OfCreate>inDatasetLock(
        datasetId,
        dataset -> {
          if (!store.datasetExists(datasetId)) {
            return new WriteOutcome.NotFound();
          }
          List<OverlapConflict> conflicts = overlapQuery.conflicts(datasetId, geom, List.of());
          if (!conflicts.isEmpty()) {
            return new WriteOutcome.Overlap(conflicts);
          }
          return new WriteOutcome.Saved(store.insert(dataset, UUID.randomUUID(), fields, null));
        });
  }

  /** Replaces geometry and properties of an active parcel if it is still at {@code expected}. */
  public WriteOutcome.OfReplace replace(
      UUID datasetId,
      UUID parcelId,
      long expectedVersion,
      Polygon geom,
      String name,
      @Nullable String description,
      @Nullable BigDecimal declaredAreaM2) {
    ParcelFields fields = new ParcelFields(geom, name, description, declaredAreaM2);
    return transactions.<WriteOutcome.OfReplace>inDatasetLock(
        datasetId,
        dataset -> {
          Optional<StoredParcel> found = store.find(datasetId, parcelId);
          if (found.isEmpty()) {
            return new WriteOutcome.NotFound();
          }
          StoredParcel current = found.get();
          if (current.version() != expectedVersion) {
            return new WriteOutcome.Stale(parcelId, current.version());
          }
          if (current.status() != ParcelStatus.ACTIVE) {
            return new WriteOutcome.Retired(parcelId);
          }
          List<OverlapConflict> conflicts =
              overlapQuery.conflicts(datasetId, geom, List.of(parcelId));
          if (!conflicts.isEmpty()) {
            return new WriteOutcome.Overlap(conflicts);
          }
          return new WriteOutcome.Saved(store.update(dataset, parcelId, fields));
        });
  }

  /**
   * Deletes a parcel that is still at {@code expected} and has no lineage: split pieces and split
   * parents stay, so the lineage remains readable.
   */
  public WriteOutcome.OfDelete delete(UUID datasetId, UUID parcelId, long expectedVersion) {
    return transactions.<WriteOutcome.OfDelete>inDatasetLock(
        datasetId,
        dataset -> {
          Optional<StoredParcel> found = store.find(datasetId, parcelId);
          if (found.isEmpty()) {
            return new WriteOutcome.NotFound();
          }
          StoredParcel current = found.get();
          if (current.version() != expectedVersion) {
            return new WriteOutcome.Stale(parcelId, current.version());
          }
          List<UUID> children = store.childIds(parcelId);
          if (!children.isEmpty()) {
            return new WriteOutcome.HasChildren(parcelId, children);
          }
          if (current.status() != ParcelStatus.ACTIVE) {
            return new WriteOutcome.Retired(parcelId);
          }
          UUID parentId = current.parentId();
          if (parentId != null) {
            return new WriteOutcome.HasParent(parcelId, parentId);
          }
          store.delete(dataset, parcelId);
          return new WriteOutcome.Deleted(parcelId);
        });
  }
}
