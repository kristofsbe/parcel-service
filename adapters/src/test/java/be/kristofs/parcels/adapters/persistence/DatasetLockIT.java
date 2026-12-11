package be.kristofs.parcels.adapters.persistence;

import static be.kristofs.parcels.adapters.persistence.Shapes.rect;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The advisory lock: transaction-scoped, on the transaction's own connection, required by writes.
 */
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({PostgisContainerConfig.class, DatasetLock.class, ParcelStore.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DatasetLockIT {

  @Autowired DatasetLock lock;
  @Autowired ParcelStore store;
  @Autowired DatasetRepository datasets;
  @Autowired EntityManager entityManager;
  @Autowired JdbcTemplate jdbc;
  @Autowired DataSource dataSource;
  @Autowired PlatformTransactionManager transactionManager;

  private final UUID datasetId = UUID.randomUUID();
  private TransactionTemplate tx;

  @BeforeEach
  void setUp() {
    tx = new TransactionTemplate(transactionManager);
    datasets.save(new DatasetEntity(datasetId, "lock"));
  }

  @Test
  void keyIsTheXorOfTheUuidHalves() {
    UUID id = new UUID(0x0123456789abcdefL, 0x0fedcba987654321L);

    assertThat(DatasetLock.keyOf(id)).isEqualTo(0x0123456789abcdefL ^ 0x0fedcba987654321L);
    assertThat(DatasetLock.keyOf(id)).isEqualTo(DatasetLock.keyOf(UUID.fromString(id.toString())));
  }

  @Test
  void lockNeedsATransaction() {
    assertThatThrownBy(() -> lock.lock(datasetId))
        .isInstanceOf(IllegalTransactionStateException.class);
    assertThat(advisoryLocks(true)).isZero();
  }

  @Test
  void lockIsOnTheTransactionConnectionAndEndsWithTheTransaction() {
    tx.executeWithoutResult(status -> {
      lock.lock(datasetId);
      // Same connection as JPA: the lock shows up for Hibernate's own backend.
      Number own =
          (Number)
              entityManager
                  .createNativeQuery(
                      "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory'"
                          + " AND granted AND pid = pg_backend_pid()"
                          + " AND classid::bigint = ?1 AND objid::bigint = ?2")
                  .setParameter(1, DatasetLock.keyOf(datasetId) >>> 32)
                  .setParameter(2, DatasetLock.keyOf(datasetId) & 0xffffffffL)
                  .getSingleResult();
      assertThat(own.longValue()).isEqualTo(1);
      assertThat(tryLockFromOtherConnection()).isFalse();
    });

    assertThat(advisoryLocks(true)).isZero();
    assertThat(tryLockFromOtherConnection()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(
      ints = {
        TransactionDefinition.ISOLATION_REPEATABLE_READ,
        TransactionDefinition.ISOLATION_SERIALIZABLE
      })
  void lockRefusesAnythingButReadCommitted(int isolation) {
    TransactionTemplate strict = new TransactionTemplate(transactionManager);
    strict.setIsolationLevel(isolation);

    assertThatThrownBy(() -> strict.executeWithoutResult(status -> lock.lock(datasetId)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("need isolation 'read committed'");
    assertThat(advisoryLocks(true)).isZero();

    TransactionTemplate readCommitted = new TransactionTemplate(transactionManager);
    readCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    LockedDataset token = readCommitted.execute(status -> lock.lock(datasetId));
    assertThat(token).hasToString("LockedDataset[" + datasetId + "]");
  }

  @Test
  void writesNeedATokenOfTheCurrentTransaction() {
    ParcelFields fields = new ParcelFields(rect(0, 0, 10, 10), "P", null, null);
    LockedDataset previous = tx.execute(status -> lock.lock(datasetId));
    assertThat(previous).isNotNull();

    assertThatThrownBy(() -> store.insert(previous, UUID.randomUUID(), fields, null))
        .isInstanceOf(IllegalTransactionStateException.class);
    assertThatThrownBy(() ->
            tx.executeWithoutResult(
                status -> store.insert(previous, UUID.randomUUID(), fields, null)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not locked by the current transaction");
    assertThat(store.findAll(datasetId)).isEmpty();

    StoredParcel written =
        tx.execute(status -> store.insert(lock.lock(datasetId), UUID.randomUUID(), fields, null));
    assertThat(written).isNotNull();
    assertThat(written.version()).isEqualTo(1);
    assertThat(store.findAll(datasetId)).hasSize(1);
  }

  private long advisoryLocks(boolean granted) {
    Long count =
        jdbc.queryForObject(
            "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND granted = ?"
                + " AND classid::bigint = ? AND objid::bigint = ?",
            Long.class,
            granted,
            DatasetLock.keyOf(datasetId) >>> 32,
            DatasetLock.keyOf(datasetId) & 0xffffffffL);
    return count == null ? -1 : count;
  }

  /** A connection outside the Spring transaction tries the same key without waiting. */
  private boolean tryLockFromOtherConnection() {
    try (Connection other = dataSource.getConnection()) {
      other.setAutoCommit(false);
      try (PreparedStatement ps = other.prepareStatement("SELECT pg_try_advisory_xact_lock(?)")) {
        ps.setLong(1, DatasetLock.keyOf(datasetId));
        try (ResultSet rs = ps.executeQuery()) {
          rs.next();
          return rs.getBoolean(1);
        } finally {
          other.rollback();
        }
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }
}
