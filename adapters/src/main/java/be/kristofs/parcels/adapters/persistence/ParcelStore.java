package be.kristofs.parcels.adapters.persistence;

import be.kristofs.parcels.core.geometry.CanonicalGrid;
import be.kristofs.parcels.core.parcel.ParcelStatus;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Polygon;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Parcel persistence for the layers above: plain records in, plain records out, entities stay here.
 * Every write needs a {@link LockedDataset} of the current transaction, so it runs under the
 * dataset's advisory lock. Writes do not check overlaps; the caller runs {@link OverlapQuery} under
 * the same lock first, and the deferred trigger checks the final state at commit.
 */
@Component
public class ParcelStore {

  private final ParcelRepository parcels;
  private final DatasetRepository datasets;

  ParcelStore(ParcelRepository parcels, DatasetRepository datasets) {
    this.parcels = parcels;
    this.datasets = datasets;
  }

  @Transactional(readOnly = true)
  public boolean datasetExists(UUID datasetId) {
    return datasets.existsById(datasetId);
  }

  /** The parcel if it exists in this dataset (any status). */
  @Transactional(readOnly = true)
  public Optional<StoredParcel> find(UUID datasetId, UUID parcelId) {
    return parcels.findByIdAndDatasetId(parcelId, datasetId).map(ParcelStore::toRecord);
  }

  /** Active parcels of the dataset, ordered by id. */
  @Transactional(readOnly = true)
  public List<StoredParcel> findActive(UUID datasetId) {
    return parcels.findByDatasetIdAndStatusOrderById(datasetId, ParcelStatus.ACTIVE).stream()
        .map(ParcelStore::toRecord)
        .toList();
  }

  /** Spatial index prefilter. PostGIS bounding boxes can include extra candidates. */
  @Transactional(readOnly = true)
  public List<StoredParcel> findActiveInBounds(UUID datasetId, Envelope bounds) {
    return parcels
        .findActiveInBounds(
            datasetId, bounds.getMinX(), bounds.getMinY(), bounds.getMaxX(), bounds.getMaxY())
        .stream()
        .map(ParcelStore::toRecord)
        .toList();
  }

  /** All parcels of the dataset including retired ones, ordered by id. */
  @Transactional(readOnly = true)
  public List<StoredParcel> findAll(UUID datasetId) {
    return parcels.findByDatasetIdOrderById(datasetId).stream().map(ParcelStore::toRecord).toList();
  }

  /** Parcels split from this one, ordered by id. */
  @Transactional(readOnly = true)
  public List<UUID> childIds(UUID parcelId) {
    return parcels.findIdsByParentId(parcelId);
  }

  /** Inserts an active parcel with version 1. */
  @Transactional(propagation = Propagation.MANDATORY)
  public StoredParcel insert(
      LockedDataset dataset, UUID parcelId, ParcelFields fields, @Nullable UUID parentId) {
    dataset.requireHeld();
    ParcelEntity entity =
        new ParcelEntity(parcelId, dataset.datasetId(), fields.name(), fields.geom(), parentId);
    entity.setDescription(fields.description());
    entity.setDeclaredAreaM2(fields.declaredAreaM2());
    return toRecord(parcels.saveAndFlush(entity));
  }

  /** Replaces geometry and properties; the version goes up by one. */
  @Transactional(propagation = Propagation.MANDATORY)
  public StoredParcel update(LockedDataset dataset, UUID parcelId, ParcelFields fields) {
    ParcelEntity entity = load(dataset, parcelId);
    entity.setGeom(fields.geom());
    entity.setName(fields.name());
    entity.setDescription(fields.description());
    entity.setDeclaredAreaM2(fields.declaredAreaM2());
    entity.touch();
    return toRecord(parcels.saveAndFlush(entity));
  }

  /** Marks the parcel retired (after a split); the version goes up by one. */
  @Transactional(propagation = Propagation.MANDATORY)
  public StoredParcel retire(LockedDataset dataset, UUID parcelId) {
    ParcelEntity entity = load(dataset, parcelId);
    entity.setStatus(ParcelStatus.RETIRED);
    return toRecord(parcels.saveAndFlush(entity));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void delete(LockedDataset dataset, UUID parcelId) {
    parcels.delete(load(dataset, parcelId));
    parcels.flush();
  }

  private ParcelEntity load(LockedDataset dataset, UUID parcelId) {
    dataset.requireHeld();
    return parcels
        .findByIdAndDatasetId(parcelId, dataset.datasetId())
        .orElseThrow(() ->
            new IllegalArgumentException(
                "parcel " + parcelId + " is not in dataset " + dataset.datasetId()));
  }

  private static StoredParcel toRecord(ParcelEntity e) {
    // Hibernate reads geometries back with a floating precision model; restore the grid factory.
    Polygon geom = (Polygon) CanonicalGrid.FACTORY.createGeometry(e.getGeom());
    return new StoredParcel(
        e.getId(),
        e.getDatasetId(),
        e.getName(),
        e.getDescription(),
        e.getDeclaredAreaM2(),
        geom,
        e.getVersion(),
        e.getStatus(),
        e.getParentId(),
        e.getCreatedAt(),
        e.getUpdatedAt());
  }
}
