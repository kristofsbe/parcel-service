package be.kristofs.parcels.adapters.persistence;

import java.time.Instant;
import java.util.UUID;

/** A dataset as stored, detached from JPA. */
public record StoredDataset(UUID id, String name, Instant createdAt) {}
