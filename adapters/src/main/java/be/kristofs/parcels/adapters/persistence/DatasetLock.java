package be.kristofs.parcels.adapters.persistence;

import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The per-dataset writer lock: {@code pg_advisory_xact_lock} on a key derived from the dataset id.
 * It is held until the transaction ends, so a second writer to the same dataset waits until the
 * first has committed and then, under READ COMMITTED, sees its rows. See ADR-005.
 */
@Component
public class DatasetLock {

  /** PostgreSQL's name for READ COMMITTED in {@code transaction_isolation}. */
  static final String REQUIRED_ISOLATION = "read committed";

  private final JdbcTemplate jdbc;
  private final DataSource dataSource;

  public DatasetLock(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
    this.dataSource =
        Objects.requireNonNull(jdbc.getDataSource(), "JdbcTemplate has no DataSource");
  }

  /**
   * 64-bit advisory lock key: the two halves of the UUID XOR'd. Deterministic and computed in Java,
   * so it does not depend on PostgreSQL's internal hash functions. Two datasets sharing a key only
   * serialize each other's writers; correctness is unaffected.
   */
  public static long keyOf(UUID datasetId) {
    return datasetId.getMostSignificantBits() ^ datasetId.getLeastSignificantBits();
  }

  /**
   * Blocks until the current transaction holds the dataset's lock. Must be the first statement of
   * every write transaction. Requires an active transaction: the lock is released when it ends.
   *
   * <p>Refuses (throws, so the transaction rolls back) unless the transaction runs at READ
   * COMMITTED: under REPEATABLE READ or SERIALIZABLE the snapshot dates from this statement, before
   * the wait, so the overlap query after it would not see the previous writer's rows (ADR-005). The
   * isolation level is read in the same statement, so the lock stays the first statement.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public LockedDataset lock(UUID datasetId) {
    Object holder = currentConnectionHolder();
    if (holder == null) {
      throw new IllegalStateException(
          "the transaction exposes no JDBC connection; the lock would not cover the writes");
    }
    String isolation =
        jdbc.queryForObject(
            "SELECT pg_advisory_xact_lock(?)::text AS locked,"
                + " current_setting('transaction_isolation') AS isolation",
            (rs, row) -> rs.getString("isolation"),
            keyOf(datasetId));
    if (!REQUIRED_ISOLATION.equals(isolation)) {
      throw new IllegalStateException(
          "dataset writes need isolation '" + REQUIRED_ISOLATION + "', not '" + isolation + "'");
    }
    return new LockedDataset(datasetId, dataSource, holder);
  }

  private @Nullable Object currentConnectionHolder() {
    return TransactionSynchronizationManager.getResource(dataSource);
  }
}
