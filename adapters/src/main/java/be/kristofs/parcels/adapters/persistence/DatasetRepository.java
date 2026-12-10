package be.kristofs.parcels.adapters.persistence;

import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/** Datasets. */
public interface DatasetRepository extends JpaRepository<DatasetEntity, UUID> {}
