/**
 * Transactional write services. Every write runs in one READ COMMITTED transaction whose first
 * statement is the dataset's advisory lock (see ADR-005).
 */
@NullMarked
package be.kristofs.parcels.app.service;

import org.jspecify.annotations.NullMarked;
