package be.kristofs.parcels.adapters.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.CreationTimestamp;
import org.springframework.data.domain.Persistable;

/** A set of parcels that are checked against each other; the unit of the writer lock. */
@Entity
@Table(name = "dataset")
public class DatasetEntity implements Persistable<UUID> {

  @Id private UUID id;

  @Column(nullable = false)
  private String name;

  @CreationTimestamp
  @Column(name = "created_at", nullable = false, updatable = false)
  private Instant createdAt;

  @Transient private boolean isNew = true;

  /** For JPA only. */
  @SuppressWarnings("NullAway.Init")
  protected DatasetEntity() {}

  public DatasetEntity(UUID id, String name) {
    this.id = id;
    this.name = name;
    this.createdAt = Instant.now();
  }

  @Override
  public UUID getId() {
    return id;
  }

  public String getName() {
    return name;
  }

  public Instant getCreatedAt() {
    return createdAt;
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
