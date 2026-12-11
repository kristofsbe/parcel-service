package be.kristofs.parcels.app.service;

import static be.kristofs.parcels.app.service.Db.rect;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.assertj.core.api.Assertions.within;

import be.kristofs.parcels.adapters.persistence.DatasetLock;
import be.kristofs.parcels.app.service.WriteOutcome.Overlap;
import be.kristofs.parcels.app.service.WriteOutcome.Saved;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.locationtech.jts.geom.Polygon;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Two writers, two threads, two connections, real transactions, released at the same moment.
 * Overlap, containment and equality: exactly one winner, every iteration. A legal shared edge: both
 * win. The persisted state is checked by native SQL after every iteration.
 *
 * <p>Two placements of the pause point. {@code BEFORE_LOCK}: a barrier holds both writers inside
 * their transactions right before the lock call and releases them together. {@code
 * AFTER_OVERLAP_QUERY}: the first writer holds the lock and has run its overlap query; the second
 * is shown to be waiting on the advisory lock (pg_locks) before the first is released.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(ServiceTestConfig.class)
class ParcelWriteRaceIT {

  /** Iterations per pair and placement. */
  static final int ITERATIONS = 20;

  private static final long TIMEOUT_S = 15;

  /** Writer A always draws the same square; writer B's shape defines the pair. */
  enum Pair {
    OVERLAP(25.0),
    CONTAINMENT(36.0),
    EQUALITY(100.0),
    SHARED_EDGE(0.0);

    final double overlapArea;

    Pair(double overlapArea) {
      this.overlapArea = overlapArea;
    }

    Polygon a() {
      return rect(0, 0, 10, 10);
    }

    Polygon b() {
      return switch (this) {
        case OVERLAP -> rect(5, 5, 15, 15);
        case CONTAINMENT -> rect(2, 2, 8, 8);
        case EQUALITY -> rect(0, 0, 10, 10);
        case SHARED_EDGE -> rect(10, 0, 20, 10);
      };
    }

    boolean conflicting() {
      return overlapArea > 0;
    }
  }

  @Autowired ParcelWriteService service;
  @Autowired RaceGate gate;
  @Autowired JdbcTemplate jdbc;

  private Db db;
  private ExecutorService pool;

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

  @ParameterizedTest(name = "{0}")
  @EnumSource(Pair.class)
  void releasedTogetherBeforeTheLock(Pair pair) throws Exception {
    for (int i = 0; i < ITERATIONS; i++) {
      UUID dataset = db.newDataset();
      CyclicBarrier barrier = new CyclicBarrier(2);
      gate.beforeLock = () -> await(barrier);

      Future<WriteOutcome.OfCreate> a = pool.submit(create(dataset, pair.a(), "A"));
      Future<WriteOutcome.OfCreate> b = pool.submit(create(dataset, pair.b(), "B"));
      List<WriteOutcome.OfCreate> outcomes = List.of(get(a), get(b));

      checkIteration(pair, dataset, outcomes, i);
    }
    System.out.printf(
        "race %s before lock: %d iterations, %s each time%n",
        pair, ITERATIONS, pair.conflicting() ? "exactly one winner" : "both won");
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Pair.class)
  void secondWriterWaitsForTheFirstToCommit(Pair pair) throws Exception {
    for (int i = 0; i < ITERATIONS; i++) {
      UUID dataset = db.newDataset();
      AtomicReference<Thread> firstThread = new AtomicReference<>();
      CountDownLatch firstQueried = new CountDownLatch(1);
      CountDownLatch releaseFirst = new CountDownLatch(1);
      gate.afterOverlapQuery =
          () -> {
            if (Thread.currentThread() == firstThread.get()) {
              firstQueried.countDown();
              await(releaseFirst);
            }
          };

      Future<WriteOutcome.OfCreate> first =
          pool.submit(() -> {
            firstThread.set(Thread.currentThread());
            return create(dataset, pair.a(), "A").call();
          });
      assertThat(firstQueried.await(TIMEOUT_S, TimeUnit.SECONDS)).isTrue();
      Future<WriteOutcome.OfCreate> second = pool.submit(create(dataset, pair.b(), "B"));
      awaitWaitingOnLock(dataset);
      assertThat(second.isDone())
          .as("second writer finished while the first held the lock")
          .isFalse();
      releaseFirst.countDown();

      WriteOutcome.OfCreate firstOutcome = get(first);
      WriteOutcome.OfCreate secondOutcome = get(second);
      assertThat(firstOutcome).isInstanceOf(Saved.class);
      checkIteration(pair, dataset, List.of(firstOutcome, secondOutcome), i);
    }
    System.out.printf(
        "race %s after overlap query: %d iterations, second writer waited each time, %s%n",
        pair, ITERATIONS, pair.conflicting() ? "exactly one winner" : "both won");
  }

  private void checkIteration(
      Pair pair, UUID dataset, List<WriteOutcome.OfCreate> outcomes, int iteration) {
    String where = pair + " iteration " + iteration + ": " + outcomes;
    List<Saved> winners =
        outcomes.stream().filter(Saved.class::isInstance).map(Saved.class::cast).toList();
    List<Overlap> losers =
        outcomes.stream().filter(Overlap.class::isInstance).map(Overlap.class::cast).toList();

    if (pair.conflicting()) {
      assertThat(winners).as(where).hasSize(1);
      assertThat(losers).as(where).hasSize(1);
      Saved winner = winners.getFirst();
      assertThat(losers.getFirst().conflicts())
          .as(where)
          .singleElement()
          .satisfies(c -> {
            assertThat(c.parcelId()).isEqualTo(winner.parcel().id());
            assertThat(c.overlapAreaM2()).isCloseTo(pair.overlapArea, within(1e-6));
          });
    } else {
      assertThat(winners).as(where).hasSize(2);
    }
    assertThat(db.activeRows(dataset)).as(where).isEqualTo(winners.size());
    assertThat(db.activeOverlapPairs(dataset)).as(where).isZero();
    for (Saved w : winners) {
      assertThat(db.storedEquals(w.parcel().id(), w.parcel().geom())).as(where).isTrue();
    }
  }

  private Callable<WriteOutcome.OfCreate> create(UUID dataset, Polygon geom, String name) {
    return () -> service.create(dataset, geom, name, null, null);
  }

  /** Polls pg_locks until a backend waits for this dataset's advisory lock. */
  private void awaitWaitingOnLock(UUID dataset) throws InterruptedException {
    long key = DatasetLock.keyOf(dataset);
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
    fail("second writer never waited on the advisory lock of dataset " + dataset);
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
