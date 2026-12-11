package be.kristofs.parcels.adapters.persistence;

import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Proof that the current transaction holds the advisory lock of one dataset. Only {@link
 * DatasetLock#lock(UUID)} creates one, and every {@link ParcelStore} write requires one, so no
 * write path can skip the lock. A token is valid only inside the transaction that took the lock.
 */
public final class LockedDataset {

  private final UUID datasetId;
  private final DataSource dataSource;

  /** The transaction's JDBC connection holder: the advisory lock lives on that connection. */
  private final Object connectionHolder;

  LockedDataset(UUID datasetId, DataSource dataSource, Object connectionHolder) {
    this.datasetId = datasetId;
    this.dataSource = dataSource;
    this.connectionHolder = connectionHolder;
  }

  public UUID datasetId() {
    return datasetId;
  }

  /**
   * Throws unless this token was taken by the current transaction. Spring binds a new connection
   * holder per transaction and unbinds it at the end, so a token kept beyond its transaction fails.
   */
  @SuppressWarnings("ReferenceEquality") // identity of the transaction's holder is the point
  void requireHeld() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.getResource(dataSource) != connectionHolder) {
      throw new IllegalStateException(
          "dataset " + datasetId + " is not locked by the current transaction");
    }
  }

  @Override
  public String toString() {
    return "LockedDataset[" + datasetId + "]";
  }
}
