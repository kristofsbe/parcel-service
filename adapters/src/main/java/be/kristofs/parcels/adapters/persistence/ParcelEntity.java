package be.kristofs.parcels.adapters.persistence;

import be.kristofs.parcels.core.parcel.ParcelStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;
import org.jspecify.annotations.Nullable;
import org.locationtech.jts.geom.Polygon;
import org.springframework.data.domain.Persistable;

/**
 * A parcel row. The geometry is a JTS polygon with SRID 3812 on the 1 mm grid; the database checks
 * validity, area and holes again.
 */
@Entity
@Table(name = "parcel")
class ParcelEntity implements Persistable<UUID> {

  /** The contract starts versions at 1; Hibernate keeps a preset version on insert. */
  public static final long FIRST_VERSION = 1;

  @Id private UUID id;

  @Column(name = "dataset_id", nullable = false, updatable = false)
  private UUID datasetId;

  @Column(nullable = false)
  private String name;

  private @Nullable String description;

  @Column(name = "declared_area_m2")
  private @Nullable BigDecimal declaredAreaM2;

  @Column(nullable = false, columnDefinition = "geometry(Polygon,3812)")
  private Polygon geom;

  @Version
  @Column(nullable = false)
  private long version = FIRST_VERSION;

  @Convert(converter = ParcelStatusConverter.class)
  @Column(nullable = false)
  private ParcelStatus status;

  @Column(name = "parent_id", updatable = false)
  private @Nullable UUID parentId;

  @CreationTimestamp
  @Column(name = "created_at", nullable = false, updatable = false)
  private Instant createdAt;

  @UpdateTimestamp
  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  @Transient private boolean isNew = true;

  /** For JPA only. */
  @SuppressWarnings("NullAway.Init")
  protected ParcelEntity() {}

  public ParcelEntity(UUID id, UUID datasetId, String name, Polygon geom, @Nullable UUID parentId) {
    this.id = id;
    this.datasetId = datasetId;
    this.name = name;
    this.geom = geom;
    this.status = ParcelStatus.ACTIVE;
    this.parentId = parentId;
    this.createdAt = Instant.now();
    this.updatedAt = this.createdAt;
  }

  @Override
  public UUID getId() {
    return id;
  }

  public UUID getDatasetId() {
    return datasetId;
  }

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public @Nullable String getDescription() {
    return description;
  }

  public void setDescription(@Nullable String description) {
    this.description = description;
  }

  public @Nullable BigDecimal getDeclaredAreaM2() {
    return declaredAreaM2;
  }

  public void setDeclaredAreaM2(@Nullable BigDecimal declaredAreaM2) {
    this.declaredAreaM2 = declaredAreaM2;
  }

  public Polygon getGeom() {
    return geom;
  }

  public void setGeom(Polygon geom) {
    this.geom = geom;
  }

  /**
   * Marks the row changed even when every field is equal, so a replace always gets a new version:
   * Hibernate skips the update (and the version bump) of an entity whose fields did not change.
   */
  void touch() {
    Instant now = Instant.now();
    updatedAt = now.isAfter(updatedAt) ? now : updatedAt.plusNanos(1_000);
  }

  public long getVersion() {
    return version;
  }

  public ParcelStatus getStatus() {
    return status;
  }

  public void setStatus(ParcelStatus status) {
    this.status = status;
  }

  public @Nullable UUID getParentId() {
    return parentId;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public Instant getUpdatedAt() {
    return updatedAt;
  }

  /** Ids are assigned by the application, so "new" cannot be derived from a null id. */
  @Override
  public boolean isNew() {
    return isNew;
  }

  @PostPersist
  @PostLoad
  void markNotNew() {
    isNew = false;
  }
}
