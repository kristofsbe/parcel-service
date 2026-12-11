package be.kristofs.parcels.app.service;

import be.kristofs.parcels.adapters.persistence.DatasetLock;
import be.kristofs.parcels.adapters.persistence.LockedDataset;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The only way the write services open a transaction: a new READ COMMITTED transaction whose first
 * statement is the dataset's advisory lock, then the unit of work. The unit of work may write any
 * number of rows; if it throws, or the deferred overlap trigger fails at commit, all of them roll
 * back.
 *
 * <p>Why the lock must come first and the isolation must be READ COMMITTED: the second writer waits
 * in the lock call, and its next statement (the overlap query) takes a fresh snapshot that includes
 * the first writer's commit. Under REPEATABLE READ the snapshot would date from before the wait.
 */
@Component
class DatasetTransactions {

  private final DatasetLock datasetLock;
  private final TransactionTemplate tx;

  DatasetTransactions(DatasetLock datasetLock, PlatformTransactionManager transactionManager) {
    this.datasetLock = datasetLock;
    this.tx = new TransactionTemplate(transactionManager);
    tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  <T> T inDatasetLock(UUID datasetId, Function<LockedDataset, T> unitOfWork) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      // Joining would make the lock a later statement of someone else's transaction.
      throw new IllegalStateException("dataset writes open their own transaction");
    }
    T result = tx.execute(status -> unitOfWork.apply(datasetLock.lock(datasetId)));
    if (result == null) {
      throw new IllegalStateException("unit of work returned null");
    }
    return result;
  }
}
