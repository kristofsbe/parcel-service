package be.kristofs.parcels.adapters.persistence;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/** Parcels. */
public interface ParcelRepository extends JpaRepository<ParcelEntity, UUID> {

  List<ParcelEntity> findByDatasetIdOrderById(UUID datasetId);
}
