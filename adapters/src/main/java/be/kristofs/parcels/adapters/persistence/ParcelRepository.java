package be.kristofs.parcels.adapters.persistence;

import be.kristofs.parcels.core.parcel.ParcelStatus;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Parcels. Package-private: outside this package parcels are written through {@link ParcelStore},
 * under the dataset lock.
 */
interface ParcelRepository extends JpaRepository<ParcelEntity, UUID> {

  List<ParcelEntity> findByDatasetIdOrderById(UUID datasetId);

  List<ParcelEntity> findByDatasetIdAndStatusOrderById(UUID datasetId, ParcelStatus status);

  @Query(
      value =
          """
          SELECT * FROM parcel
           WHERE dataset_id = :dataset AND status = 'active'
             AND geom && ST_MakeEnvelope(:west, :south, :east, :north, 3812)
           ORDER BY id
          """,
      nativeQuery = true)
  List<ParcelEntity> findActiveInBounds(
      @Param("dataset") UUID dataset,
      @Param("west") double west,
      @Param("south") double south,
      @Param("east") double east,
      @Param("north") double north);

  Optional<ParcelEntity> findByIdAndDatasetId(UUID id, UUID datasetId);

  @Query("select p.id from ParcelEntity p where p.parentId = :parentId order by p.id")
  List<UUID> findIdsByParentId(@Param("parentId") UUID parentId);
}
