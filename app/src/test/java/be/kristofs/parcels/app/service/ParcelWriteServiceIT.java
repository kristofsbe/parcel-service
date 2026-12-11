package be.kristofs.parcels.app.service;

import static be.kristofs.parcels.app.service.Db.rect;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import be.kristofs.parcels.adapters.persistence.ParcelFields;
import be.kristofs.parcels.adapters.persistence.ParcelStore;
import be.kristofs.parcels.adapters.persistence.StoredParcel;
import be.kristofs.parcels.app.service.WriteOutcome.Deleted;
import be.kristofs.parcels.app.service.WriteOutcome.HasChildren;
import be.kristofs.parcels.app.service.WriteOutcome.HasParent;
import be.kristofs.parcels.app.service.WriteOutcome.NotFound;
import be.kristofs.parcels.app.service.WriteOutcome.Overlap;
import be.kristofs.parcels.app.service.WriteOutcome.Retired;
import be.kristofs.parcels.app.service.WriteOutcome.Saved;
import be.kristofs.parcels.app.service.WriteOutcome.Stale;
import be.kristofs.parcels.core.parcel.ParcelStatus;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.locationtech.jts.geom.Polygon;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The write service against PostGIS, one real transaction per call. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(ServiceTestConfig.class)
class ParcelWriteServiceIT {

  @Autowired ParcelWriteService service;
  @Autowired DatasetTransactions transactions;
  @Autowired ParcelStore store;
  @Autowired RaceGate gate;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager transactionManager;

  private Db db;
  private UUID datasetId;

  @BeforeEach
  void setUp() {
    db = new Db(jdbc);
    datasetId = db.newDataset();
  }

  @AfterEach
  void resetGate() {
    gate.reset();
  }

  @Test
  void createStoresVersionOneOnTheGrid() {
    Saved saved =
        (Saved)
            service.create(datasetId, rect(0, 0, 10, 10), "P-1", "desc", new BigDecimal("99.5"));

    StoredParcel p = saved.parcel();
    assertThat(p.version()).isEqualTo(1);
    assertThat(p.status()).isEqualTo(ParcelStatus.ACTIVE);
    assertThat(p.datasetId()).isEqualTo(datasetId);
    assertThat(p.name()).isEqualTo("P-1");
    assertThat(p.description()).isEqualTo("desc");
    assertThat(p.declaredAreaM2()).isEqualByComparingTo("99.5");
    assertThat(p.geom().getPrecisionModel().isFloating()).isFalse();
    assertThat(db.storedEquals(p.id(), rect(0, 0, 10, 10))).isTrue();
  }

  @Test
  void everyWriteGoesThroughTheLockOnce() {
    AtomicInteger locks = new AtomicInteger();
    gate.beforeLock = locks::incrementAndGet;

    UUID id = created(rect(0, 0, 10, 10));
    service.replace(datasetId, id, 1, rect(0, 0, 11, 10), "P", null, null);
    service.delete(datasetId, id, 2);
    service.create(UUID.randomUUID(), rect(0, 0, 1, 1), "P", null, null);

    assertThat(locks).hasValue(4);
  }

  @Test
  void createInMissingDatasetIsNotFound() {
    assertThat(service.create(UUID.randomUUID(), rect(0, 0, 10, 10), "P", null, null))
        .isInstanceOf(NotFound.class);
  }

  @Test
  void overlappingCreateReturnsConflictsAndWritesNothing() {
    UUID a = created(rect(0, 0, 10, 10));
    UUID b = created(rect(10, 0, 20, 10)); // shared edge is fine

    Overlap overlap = (Overlap) service.create(datasetId, rect(8, 2, 12, 4), "P", null, null);

    assertThat(overlap.conflicts()).extracting(c -> c.parcelId()).containsExactlyInAnyOrder(a, b);
    assertThat(overlap.conflicts())
        .allSatisfy(c -> assertThat(c.overlapAreaM2()).isCloseTo(4.0, within(1e-6)));
    assertThat(db.rows(datasetId)).isEqualTo(2);
  }

  @Test
  void replaceBumpsVersionAndMayOverlapItsOwnOldShape() {
    UUID id = created(rect(0, 0, 10, 10));

    Saved saved = (Saved) service.replace(datasetId, id, 1, rect(5, 0, 15, 10), "P-2", null, null);

    assertThat(saved.parcel().version()).isEqualTo(2);
    assertThat(saved.parcel().name()).isEqualTo("P-2");
    assertThat(db.storedEquals(id, rect(5, 0, 15, 10))).isTrue();
  }

  @Test
  void replaceWithAnOldVersionIsStaleAndCarriesTheCurrentVersion() {
    UUID id = created(rect(0, 0, 10, 10));
    service.replace(datasetId, id, 1, rect(0, 0, 11, 10), "P", null, null);
    service.replace(datasetId, id, 2, rect(0, 0, 12, 10), "P", null, null);

    assertThat(service.replace(datasetId, id, 1, rect(0, 0, 5, 5), "P", null, null))
        .isEqualTo(new Stale(id, 3));
    assertThat(db.storedEquals(id, rect(0, 0, 12, 10))).isTrue();
  }

  @ParameterizedTest(name = "expected version {0}")
  @ValueSource(longs = {0, -1, Long.MIN_VALUE, Long.MAX_VALUE, 2})
  void impossibleExpectedVersionsAreStaleAndChangeNothing(long expected) {
    UUID id = created(rect(0, 0, 10, 10));

    assertThat(service.replace(datasetId, id, expected, rect(0, 0, 5, 5), "P", null, null))
        .isEqualTo(new Stale(id, 1));
    assertThat(service.delete(datasetId, id, expected)).isEqualTo(new Stale(id, 1));
    assertThat(db.storedEquals(id, rect(0, 0, 10, 10))).isTrue();
    assertThat(store.find(datasetId, id)).get().extracting(StoredParcel::version).isEqualTo(1L);
  }

  @Test
  void replaceIntoANeighbourIsAnOverlap() {
    UUID a = created(rect(0, 0, 10, 10));
    UUID b = created(rect(20, 0, 30, 10));

    Overlap overlap =
        (Overlap) service.replace(datasetId, b, 1, rect(9, 0, 30, 10), "P", null, null);

    assertThat(overlap.conflicts())
        .singleElement()
        .satisfies(c -> {
          assertThat(c.parcelId()).isEqualTo(a);
          assertThat(c.overlapAreaM2()).isCloseTo(10.0, within(1e-6));
        });
    assertThat(db.storedEquals(b, rect(20, 0, 30, 10))).isTrue();
  }

  @Test
  void replaceOfUnknownOrForeignParcelIsNotFound() {
    UUID id = created(rect(0, 0, 10, 10));
    UUID otherDataset = db.newDataset();

    assertThat(service.replace(datasetId, UUID.randomUUID(), 1, rect(0, 0, 1, 1), "P", null, null))
        .isInstanceOf(NotFound.class);
    assertThat(service.replace(otherDataset, id, 1, rect(0, 0, 1, 1), "P", null, null))
        .isInstanceOf(NotFound.class);
    assertThat(service.delete(otherDataset, id, 1)).isInstanceOf(NotFound.class);
  }

  @Test
  void splitLineageBlocksEditsAndDeletes() {
    UUID parent = created(rect(0, 0, 10, 10));
    UUID left = UUID.randomUUID();
    UUID right = UUID.randomUUID();
    // A split as one unit of work: pieces first (they overlap the still-active parent), then
    // retire the parent; the deferred trigger checks the final state.
    transactions.inDatasetLock(
        datasetId,
        dataset -> {
          store.insert(dataset, left, new ParcelFields(rect(0, 0, 4, 10), "L", null, null), parent);
          store.insert(
              dataset, right, new ParcelFields(rect(4, 0, 10, 10), "R", null, null), parent);
          return store.retire(dataset, parent);
        });

    assertThat(service.replace(datasetId, parent, 2, rect(0, 0, 9, 9), "P", null, null))
        .isEqualTo(new Retired(parent));
    assertThat(service.delete(datasetId, parent, 2))
        .isEqualTo(
            new HasChildren(
                parent,
                Stream.of(left, right).sorted(Comparator.comparing(UUID::toString)).toList()));
    assertThat(service.delete(datasetId, left, 1)).isEqualTo(new HasParent(left, parent));
    assertThat(db.activeRows(datasetId)).isEqualTo(2);
    assertThat(db.activeOverlapPairs(datasetId)).isZero();
  }

  @Test
  void deleteChecksVersionThenDeletes() {
    UUID id = created(rect(0, 0, 10, 10));

    assertThat(service.delete(datasetId, id, 7)).isEqualTo(new Stale(id, 1));
    assertThat(service.delete(datasetId, id, 1)).isEqualTo(new Deleted(id));
    assertThat(db.rows(datasetId)).isZero();
    assertThat(service.delete(datasetId, id, 1)).isInstanceOf(NotFound.class);
  }

  @Test
  void multiRowWorkRollsBackWhenTheTriggerRejectsTheSecondRow() {
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();

    assertThatThrownBy(() ->
            transactions.inDatasetLock(
                datasetId,
                dataset -> {
                  store.insert(dataset, first, fields(rect(0, 0, 10, 10)), null);
                  // Skips the overlap query on purpose: only the backstop can catch it.
                  return store.insert(dataset, second, fields(rect(5, 5, 15, 15)), null);
                }))
        .rootCause()
        .hasMessageContaining("parcel " + first)
        .hasMessageContaining("overlaps parcel " + second);
    assertThat(db.rows(datasetId)).isZero();
  }

  @Test
  void multiRowWorkRollsBackWhenFinalValidationFails() {
    assertThatThrownBy(() ->
            transactions.inDatasetLock(
                datasetId,
                dataset -> {
                  store.insert(dataset, UUID.randomUUID(), fields(rect(0, 0, 10, 10)), null);
                  store.insert(dataset, UUID.randomUUID(), fields(rect(10, 0, 20, 10)), null);
                  throw new IllegalArgumentException("final validation failed");
                }))
        .hasMessage("final validation failed");
    assertThat(db.rows(datasetId)).isZero();
  }

  @Test
  void writesRefuseToJoinAnOuterTransaction() {
    TransactionTemplate outer = new TransactionTemplate(transactionManager);

    assertThatThrownBy(() ->
            outer.executeWithoutResult(
                status -> service.create(datasetId, rect(0, 0, 10, 10), "P", null, null)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("own transaction");
    assertThat(db.rows(datasetId)).isZero();
  }

  private UUID created(Polygon geom) {
    return ((Saved) service.create(datasetId, geom, "P", null, null)).parcel().id();
  }

  private static ParcelFields fields(Polygon geom) {
    return new ParcelFields(geom, "P", null, null);
  }
}
