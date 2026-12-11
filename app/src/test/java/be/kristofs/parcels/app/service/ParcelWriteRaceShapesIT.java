package be.kristofs.parcels.app.service;

import static be.kristofs.parcels.app.service.Db.rect;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.assertj.core.api.Assertions.within;

import be.kristofs.parcels.adapters.persistence.DatasetLock;
import be.kristofs.parcels.app.service.WriteOutcome.Deleted;
import be.kristofs.parcels.app.service.WriteOutcome.NotFound;
import be.kristofs.parcels.app.service.WriteOutcome.Overlap;
import be.kristofs.parcels.app.service.WriteOutcome.Saved;
import be.kristofs.parcels.app.service.WriteOutcome.Stale;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Polygon;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Race shapes beyond two creates: replace against create, replace against replace, delete against
 * replace on the same version, and writers in different datasets (independent, unless their lock
 * keys collide, which only serializes them). Same pause points as {@link ParcelWriteRaceIT}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(ServiceTestConfig.class)
class ParcelWriteRaceShapesIT {

  static final int ITERATIONS = 10;

  private static final long TIMEOUT_S = 15;

  @Autowired ParcelWriteService service;
  @Autowired RaceGate gate;
  @Autowired JdbcTemplate jdbc;

  private Db db;
  private ExecutorService pool;
  private final AtomicReference<Thread> firstThread = new AtomicReference<>();
  private final CountDownLatch firstHeld = new CountDownLatch(1);

  @BeforeEach
  void setUp() {
    db = new Db(jdbc);
    pool = Executors.newFixedThreadPool(2);
  }

  @AfterEach
  void tearDown() {
    gate.reset();
    pool.shutdownNow();
  }

  /** A moves its parcel into the space B creates in; released together before the lock. */
  @Test
  void replaceAgainstCreate() throws Exception {
    for (int i = 0; i < ITERATIONS; i++) {
      gate.reset();
      UUID dataset = db.newDataset();
      UUID moving = created(dataset, rect(20, 0, 30, 10));
      releaseBothBeforeTheLock();

      Future<WriteOutcome.OfReplace> a =
          pool.submit(
              () -> service.replace(dataset, moving, 1, rect(0, 0, 10, 10), "A", null, null));
      Future<WriteOutcome.OfCreate> b =
          pool.submit(() -> service.create(dataset, rect(5, 0, 15, 10), "B", null, null));
      WriteOutcome ra = get(a);
      WriteOutcome rb = get(b);

      String where = "iteration " + i + ": " + ra + " / " + rb;
      assertOneWinnerNamedByTheLoser(where, ra, rb, 50.0);
      if (ra instanceof Saved) {
        assertThat(((Overlap) rb).conflicts().getFirst().parcelId()).as(where).isEqualTo(moving);
        assertThat(db.storedEquals(moving, rect(0, 0, 10, 10))).as(where).isTrue();
      } else {
        assertThat(db.storedEquals(moving, rect(20, 0, 30, 10))).as(where).isTrue();
      }
      assertThat(db.activeRows(dataset)).as(where).isEqualTo(ra instanceof Saved ? 1 : 2);
      assertThat(db.activeOverlapPairs(dataset)).as(where).isZero();
    }
  }

  /** Two parcels move into overlapping places at the same time. */
  @Test
  void replaceAgainstReplace() throws Exception {
    for (int i = 0; i < ITERATIONS; i++) {
      gate.reset();
      UUID dataset = db.newDataset();
      UUID p1 = created(dataset, rect(0, 0, 10, 10));
      UUID p2 = created(dataset, rect(40, 0, 50, 10));
      releaseBothBeforeTheLock();

      Future<WriteOutcome.OfReplace> a =
          pool.submit(() -> service.replace(dataset, p1, 1, rect(15, 0, 25, 10), "A", null, null));
      Future<WriteOutcome.OfReplace> b =
          pool.submit(() -> service.replace(dataset, p2, 1, rect(20, 0, 30, 10), "B", null, null));
      WriteOutcome ra = get(a);
      WriteOutcome rb = get(b);

      String where = "iteration " + i + ": " + ra + " / " + rb;
      assertOneWinnerNamedByTheLoser(where, ra, rb, 50.0);
      assertThat(
              db.storedEquals(p1, ra instanceof Saved ? rect(15, 0, 25, 10) : rect(0, 0, 10, 10)))
          .as(where)
          .isTrue();
      assertThat(
              db.storedEquals(p2, rb instanceof Saved ? rect(20, 0, 30, 10) : rect(40, 0, 50, 10)))
          .as(where)
          .isTrue();
      assertThat(db.activeRows(dataset)).as(where).isEqualTo(2);
      assertThat(db.activeOverlapPairs(dataset)).as(where).isZero();
    }
  }

  /** Same parcel, same expected version: one wins, the other sees the result. */
  @Test
  void deleteAgainstReplaceOnTheSameVersion() throws Exception {
    int deletes = 0;
    int replaces = 0;
    for (int i = 0; i < ITERATIONS; i++) {
      gate.reset();
      UUID dataset = db.newDataset();
      UUID id = created(dataset, rect(0, 0, 10, 10));
      releaseBothBeforeTheLock();

      Future<WriteOutcome.OfDelete> d = pool.submit(() -> service.delete(dataset, id, 1));
      Future<WriteOutcome.OfReplace> r =
          pool.submit(() -> service.replace(dataset, id, 1, rect(0, 0, 12, 10), "R", null, null));
      WriteOutcome.OfDelete rd = get(d);
      WriteOutcome.OfReplace rr = get(r);

      String where = "iteration " + i + ": " + rd + " / " + rr;
      if (rd instanceof Deleted) {
        deletes++;
        assertThat(rr).as(where).isInstanceOf(NotFound.class);
        assertThat(db.rows(dataset)).as(where).isZero();
      } else {
        replaces++;
        assertThat(rr).as(where).isInstanceOf(Saved.class);
        assertThat(((Saved) rr).parcel().version()).as(where).isEqualTo(2);
        assertThat(rd).as(where).isEqualTo(new Stale(id, 2));
        assertThat(db.storedEquals(id, rect(0, 0, 12, 10))).as(where).isTrue();
      }
    }
    System.out.printf(
        "race delete vs replace: %d iterations, delete won %d, replace won %d%n",
        ITERATIONS, deletes, replaces);
  }

  /**
   * Different datasets are independent: while the first writer holds its dataset's lock, a writer
   * of the same shape in another dataset commits without waiting.
   */
  @Test
  void otherDatasetDoesNotWait() throws Exception {
    UUID first = db.newDataset();
    UUID second = db.newDataset();
    assertThat(DatasetLock.keyOf(first)).isNotEqualTo(DatasetLock.keyOf(second));
    CountDownLatch release = holdFirstWriterAfterItsOverlapQuery();

    Future<WriteOutcome.OfCreate> a = pool.submit(asFirst(first, rect(0, 0, 10, 10)));
    awaitHeld();
    WriteOutcome.OfCreate b = get(pool.submit(create(second, rect(0, 0, 10, 10))));
    assertThat(b).isInstanceOf(Saved.class);
    assertThat(a.isDone()).isFalse();
    release.countDown();

    assertThat(get(a)).isInstanceOf(Saved.class);
    assertThat(db.activeRows(first)).isEqualTo(1);
    assertThat(db.activeRows(second)).isEqualTo(1);
  }

  /**
   * Two dataset ids with the same 64-bit lock key (halves swapped; the first has the sign bit set):
   * the second writer waits for the first, then both commit, each in its own dataset.
   */
  @Test
  void collidingLockKeysOnlySerialize() throws Exception {
    long hi = 0x8000_0000_0000_0001L ^ System.nanoTime();
    long lo = UUID.randomUUID().getLeastSignificantBits();
    UUID first = new UUID(hi, lo);
    UUID second = new UUID(lo, hi);
    assertThat(DatasetLock.keyOf(first)).isEqualTo(DatasetLock.keyOf(second));
    for (UUID id : List.of(first, second)) {
      jdbc.update("INSERT INTO dataset (id, name) VALUES (?, 'collision')", id);
    }
    CountDownLatch release = holdFirstWriterAfterItsOverlapQuery();

    Future<WriteOutcome.OfCreate> a = pool.submit(asFirst(first, rect(0, 0, 10, 10)));
    awaitHeld();
    Future<WriteOutcome.OfCreate> b = pool.submit(create(second, rect(0, 0, 10, 10)));
    awaitWaitingOnLock(DatasetLock.keyOf(second));
    assertThat(b.isDone()).isFalse();
    release.countDown();

    assertThat(get(a)).isInstanceOf(Saved.class);
    assertThat(get(b)).isInstanceOf(Saved.class);
    assertThat(db.activeRows(first)).isEqualTo(1);
    assertThat(db.activeRows(second)).isEqualTo(1);
  }

  private static void assertOneWinnerNamedByTheLoser(
      String where, WriteOutcome a, WriteOutcome b, double area) {
    List<WriteOutcome> outcomes = List.of(a, b);
    assertThat(outcomes).as(where).filteredOn(Saved.class::isInstance).hasSize(1);
    assertThat(outcomes).as(where).filteredOn(Overlap.class::isInstance).hasSize(1);
    Overlap loser = (Overlap) (a instanceof Overlap ? a : b);
    Saved winner = (Saved) (a instanceof Saved ? a : b);
    assertThat(loser.conflicts())
        .as(where)
        .singleElement()
        .satisfies(c -> {
          assertThat(c.overlapAreaM2()).isCloseTo(area, within(1e-6));
          assertThat(c.parcelId()).isEqualTo(winner.parcel().id());
        });
  }

  private void releaseBothBeforeTheLock() {
    CyclicBarrier barrier = new CyclicBarrier(2);
    gate.beforeLock = () -> await(barrier);
  }

  private CountDownLatch holdFirstWriterAfterItsOverlapQuery() {
    CountDownLatch release = new CountDownLatch(1);
    gate.afterOverlapQuery =
        () -> {
          if (Thread.currentThread() == firstThread.get()) {
            firstHeld.countDown();
            await(release);
          }
        };
    return release;
  }

  private Callable<WriteOutcome.OfCreate> asFirst(UUID dataset, Polygon geom) {
    return () -> {
      firstThread.set(Thread.currentThread());
      return create(dataset, geom).call();
    };
  }

  private void awaitHeld() throws InterruptedException {
    assertThat(firstHeld.await(TIMEOUT_S, TimeUnit.SECONDS)).isTrue();
  }

  private UUID created(UUID dataset, Polygon geom) {
    return ((Saved) service.create(dataset, geom, "P", null, null)).parcel().id();
  }

  private Callable<WriteOutcome.OfCreate> create(UUID dataset, Polygon geom) {
    return () -> service.create(dataset, geom, "P", null, null);
  }

  private void awaitWaitingOnLock(long key) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_S);
    while (System.nanoTime() < deadline) {
      Long waiting =
          jdbc.queryForObject(
              "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted"
                  + " AND classid::bigint = ? AND objid::bigint = ?",
              Long.class,
              key >>> 32,
              key & 0xffffffffL);
      if (waiting != null && waiting == 1) {
        return;
      }
      Thread.sleep(5);
    }
    fail("second writer never waited on advisory lock key " + key);
  }

  private static <T> T get(Future<T> future) throws Exception {
    try {
      return future.get(TIMEOUT_S, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      throw e;
    }
  }

  private static void await(CyclicBarrier barrier) {
    try {
      barrier.await(TIMEOUT_S, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    } catch (BrokenBarrierException | TimeoutException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(TIMEOUT_S, TimeUnit.SECONDS)) {
        throw new IllegalStateException("latch timed out");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
