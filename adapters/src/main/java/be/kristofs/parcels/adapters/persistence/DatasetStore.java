package be.kristofs.parcels.adapters.persistence;

import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Dataset persistence for the layers above: plain records in and out. Creating a dataset needs no
 * lock: no parcel can reference it before it exists.
 */
@Component
public class DatasetStore {

  private final DatasetRepository datasets;

  DatasetStore(DatasetRepository datasets) {
    this.datasets = datasets;
  }

  /** Inserts a dataset with a new id. */
  @Transactional
  public StoredDataset create(String name) {
    DatasetEntity saved = datasets.saveAndFlush(new DatasetEntity(UUID.randomUUID(), name));
    return toRecord(saved);
  }

  @Transactional(readOnly = true)
  public Optional<StoredDataset> find(UUID datasetId) {
    return datasets.findById(datasetId).map(DatasetStore::toRecord);
  }

  private static StoredDataset toRecord(DatasetEntity e) {
    return new StoredDataset(e.getId(), e.getName(), e.getCreatedAt());
  }
}
