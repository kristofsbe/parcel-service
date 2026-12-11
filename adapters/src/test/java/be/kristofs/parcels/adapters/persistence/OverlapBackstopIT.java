package be.kristofs.parcels.adapters.persistence;

import static be.kristofs.parcels.adapters.persistence.Shapes.rect;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Polygon;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The deferred overlap trigger (V2), driven by plain JDBC without the advisory lock. It rejects an
 * overlapping final state, but cannot see a concurrent transaction's uncommitted rows: the negative
 * control shows two overlapping writers both committing. That is why the lock is the guard.
 */
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(PostgisContainerConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OverlapBackstopIT {

  /** Iterations of the commit race in the negative control. */
  static final int CONTROL_ITERATIONS = 20;

  private static final String EXCLUSION_VIOLATION = "23P01";

  @Autowired DataSource dataSource;
  @Autowired JdbcTemplate jdbc;

  private UUID datasetId = UUID.randomUUID();

  @BeforeEach
  void createDataset() {
    datasetId = newDataset();
  }

  @Test
  void rejectsOverlapWrittenInOneTransactionAndKeepsNothing() throws SQLException {
    UUID a = UUID.randomUUID();
    UUID b = UUID.randomUUID();
    try (Connection c = begin()) {
      insert(c, datasetId, a, rect(0, 0, 10, 10), null);
      insert(c, datasetId, b, rect(5, 5, 15, 15), null); // deferred: no error yet

      assertThatThrownBy(c::commit)
          .isInstanceOfSatisfying(
              SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(EXCLUSION_VIOLATION))
          .hasMessageContaining(a.toString())
          .hasMessageContaining(b.toString());
    }
    assertThat(rows(datasetId)).isZero();
  }

  @Test
  void rejectsContainmentAndEqualityAgainstCommittedRows() throws SQLException {
    commitInsert(datasetId, rect(0, 0, 10, 10));

    assertThatThrownBy(() -> commitInsert(datasetId, rect(2, 2, 8, 8)))
        .isInstanceOfSatisfying(
            SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(EXCLUSION_VIOLATION));
    assertThatThrownBy(() -> commitInsert(datasetId, rect(0, 0, 10, 10)))
        .isInstanceOfSatisfying(
            SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(EXCLUSION_VIOLATION));
    assertThat(rows(datasetId)).isEqualTo(1);
  }

  @Test
  void acceptsSharedEdgesCornersAndOtherDatasets() throws SQLException {
    commitInsert(datasetId, rect(0, 0, 10, 10));
    commitInsert(datasetId, rect(10, 0, 20, 10));
    commitInsert(datasetId, rect(10, 10, 20, 20));
    commitInsert(newDataset(), rect(0, 0, 10, 10));

    assertThat(rows(datasetId)).isEqualTo(3);
  }

  @Test
  void rejectsUpdateIntoOverlap() throws SQLException {
    commitInsert(datasetId, rect(0, 0, 10, 10));
    UUID moving = commitInsert(datasetId, rect(20, 0, 30, 10));

    try (Connection c = begin()) {
      update(
          c,
          "UPDATE parcel SET geom = ST_GeomFromText(?, 3812) WHERE id = ?",
          rect(9, 0, 19, 10).toText(),
          moving);
      assertThatThrownBy(c::commit)
          .isInstanceOfSatisfying(
              SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(EXCLUSION_VIOLATION));
    }
  }

  @Test
  void rejectsReactivatingAnOverlappedRetiredParcel() throws SQLException {
    UUID old = commitInsert(datasetId, rect(0, 0, 10, 10));
    try (Connection c = begin()) {
      update(c, "UPDATE parcel SET status = 'retired' WHERE id = ?", old);
      c.commit();
    }
    commitInsert(datasetId, rect(0, 0, 10, 10)); // retired parcels do not count

    try (Connection c = begin()) {
      update(c, "UPDATE parcel SET status = 'active' WHERE id = ?", old);
      assertThatThrownBy(c::commit)
          .isInstanceOfSatisfying(
              SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(EXCLUSION_VIOLATION));
    }
  }

  @Test
  void rejectsMovingAParcelIntoADatasetWhereItOverlaps() throws SQLException {
    commitInsert(datasetId, rect(0, 0, 10, 10));
    UUID elsewhere = commitInsert(newDataset(), rect(2, 2, 8, 8));

    try (Connection c = begin()) {
      update(c, "UPDATE parcel SET dataset_id = ? WHERE id = ?", datasetId, elsewhere);
      assertThatThrownBy(c::commit)
          .isInstanceOfSatisfying(
              SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(EXCLUSION_VIOLATION));
    }
    assertThat(rows(datasetId)).isEqualTo(1);
  }

  /**
   * The deferred check re-reads the row by id at commit. If the id changes after the insert, the
   * insert's check finds nothing, so the id change itself must queue a check.
   */
  @Test
  void rejectsAnOverlappingRowWhoseIdChangesInTheSameTransaction() throws SQLException {
    commitInsert(datasetId, rect(0, 0, 10, 10));
    UUID inserted = UUID.randomUUID();
    UUID renamed = UUID.randomUUID();

    try (Connection c = begin()) {
      insert(c, datasetId, inserted, rect(5, 5, 15, 15), null);
      update(c, "UPDATE parcel SET id = ? WHERE id = ?", renamed, inserted);
      assertThatThrownBy(c::commit)
          .isInstanceOfSatisfying(
              SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(EXCLUSION_VIOLATION));
    }
    assertThat(rows(datasetId)).isEqualTo(1);
    assertThat(activeOverlapPairs(datasetId)).isZero();
  }

  @Test
  void splitInOneTransactionPassesEvenWithPiecesInsertedBeforeTheParentIsRetired()
      throws SQLException {
    UUID parent = commitInsert(datasetId, rect(0, 0, 10, 10));
    UUID left = UUID.randomUUID();
    UUID right = UUID.randomUUID();

    try (Connection c = begin()) {
      // While the parent is still active the pieces overlap it; the check runs at commit.
      insert(c, datasetId, left, rect(0, 0, 4, 10), parent);
      insert(c, datasetId, right, rect(4, 0, 10, 10), parent);
      update(c, "UPDATE parcel SET status = 'retired', version = version + 1 WHERE id = ?", parent);
      c.commit();
    }

    assertThat(activeOverlapPairs(datasetId)).isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM parcel WHERE parent_id = ? AND status = 'active'",
                Long.class,
                parent))
        .isEqualTo(2);
  }

  /**
   * Control for the millimetre copy: on the 999 integer-millimetre points inside the slanted edge
   * (0,0)-(3,7), the overlap predicate on metre doubles reports a sliver overlap for many legal
   * T-junctions; on {@code geom_mm} for none. The count is printed (ADR-005).
   */
  @Test
  void metreDoublesMisjudgeTJunctionsTheMillimetreCopyDoesNot() {
    String perK =
        """
        WITH k AS (SELECT generate_series(1, 999) AS k),
        g AS (
          SELECT ST_GeomFromText(format(
                   'POLYGON((650000 670000,650010 670000,650010 670007,650003 670007,%s %s,650000 670000))',
                   (650000000 + 3 * k) / 1000.0, (670000000 + 7 * k) / 1000.0), 3812) AS a,
                 ST_GeomFromText(
                   'POLYGON((650000 670000,650003 670007,649995 670007,649995 670000,650000 670000))',
                   3812) AS b
            FROM k)
        SELECT count(*) FILTER (WHERE ST_Intersects(a, b) AND NOT ST_Touches(a, b)),
               count(*) FILTER (WHERE ST_Intersects(mm(a), mm(b)) AND NOT ST_Touches(mm(a), mm(b)))
          FROM g
        """
            .replace("mm(a)", MM.formatted("a"))
            .replace("mm(b)", MM.formatted("b"));
    long[] counts =
        jdbc.queryForObject(perK, (rs, row) -> new long[] {rs.getLong(1), rs.getLong(2)});
    assertThat(counts).isNotNull();
    System.out.printf(
        "T-junctions misjudged as overlap: metres %d of 999, millimetres %d of 999%n",
        counts[0], counts[1]);
    assertThat(counts[0]).isPositive();
    assertThat(counts[1]).isZero();
  }

  /** Same expression as the generated column {@code geom_mm} in V2. */
  private static final String MM = "ST_SnapToGrid(ST_SetSRID(ST_Scale(%s, 1000, 1000), 0), 1)";

  @Test
  void acceptsTJunctionsThatMetreDoublesWouldMisjudge() throws SQLException {
    for (int k : new int[] {1, 3}) {
      for (boolean teeOnLeft : new boolean[] {false, true}) {
        UUID dataset = newDataset();
        Polygon[] shapes = Shapes.tJunction(k, teeOnLeft);
        commitInsert(dataset, shapes[0]);
        commitInsert(dataset, shapes[1]);
        assertThat(rows(dataset)).isEqualTo(2);
        assertThat(
                jdbc.queryForObject(
                    "SELECT bool_and(geom_mm IS NOT NULL) FROM parcel WHERE dataset_id = ?",
                    Boolean.class,
                    dataset))
            .isTrue();
      }
    }
  }

  /**
   * Negative control, deterministic: each transaction runs its deferred check (SET CONSTRAINTS ALL
   * IMMEDIATE) while the other's insert is uncommitted, exactly the window of a commit race. Both
   * checks pass, both commit, and the dataset ends with two overlapping active parcels.
   */
  @Test
  void negativeControlCheckWindowLetsBothOverlappingWritersCommit() throws SQLException {
    try (Connection c1 = begin();
        Connection c2 = begin()) {
      insert(c1, datasetId, UUID.randomUUID(), rect(0, 0, 10, 10), null);
      insert(c2, datasetId, UUID.randomUUID(), rect(5, 5, 15, 15), null);
      setConstraintsImmediate(c1);
      setConstraintsImmediate(c2);
      c1.commit();
      c2.commit();
    }

    assertThat(rows(datasetId)).isEqualTo(2);
    assertThat(activeOverlapPairs(datasetId)).isEqualTo(1);
  }

  /**
   * Negative control, racing commits: two connections, no advisory lock, both insert overlapping
   * parcels, a barrier, then both commit at once. Each iteration ends with one or two commits; the
   * counts are printed. Rejections carry 23P01. See ADR-005 for the observed numbers.
   */
  @Test
  void negativeControlRacingCommitsWithoutTheLock() throws Exception {
    int both = 0;
    int one = 0;
    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      for (int i = 0; i < CONTROL_ITERATIONS; i++) {
        UUID dataset = newDataset();
        CyclicBarrier barrier = new CyclicBarrier(2);
        Future<@Nullable String> first =
            pool.submit(() -> insertAndCommitAfter(barrier, dataset, rect(0, 0, 10, 10)));
        Future<@Nullable String> second =
            pool.submit(() -> insertAndCommitAfter(barrier, dataset, rect(5, 5, 15, 15)));
        List<@Nullable String> states = new ArrayList<>();
        states.add(first.get(30, TimeUnit.SECONDS));
        states.add(second.get(30, TimeUnit.SECONDS));

        long committed = states.stream().filter(s -> s == null).count();
        assertThat(states).allSatisfy(s -> assertThat(s).isIn(null, EXCLUSION_VIOLATION));
        assertThat(committed).isBetween(1L, 2L);
        assertThat(rows(dataset)).isEqualTo(committed);
        assertThat(activeOverlapPairs(dataset)).isEqualTo(committed - 1);
        if (committed == 2) {
          both++;
        } else {
          one++;
        }
      }
    }
    System.out.printf(
        "negative control: %d iterations, both committed %d, one rejected by trigger %d%n",
        CONTROL_ITERATIONS, both, one);
    assertThat(both + one).isEqualTo(CONTROL_ITERATIONS);
  }

  /** Returns null when committed, else the SQLSTATE of the failed commit. */
  private @Nullable String insertAndCommitAfter(CyclicBarrier barrier, UUID dataset, Polygon geom)
      throws Exception {
    try (Connection c = begin()) {
      insert(c, dataset, UUID.randomUUID(), geom, null);
      barrier.await(10, TimeUnit.SECONDS);
      try {
        c.commit();
        return null;
      } catch (SQLException e) {
        return e.getSQLState();
      }
    }
  }

  private UUID newDataset() {
    UUID id = UUID.randomUUID();
    jdbc.update("INSERT INTO dataset (id, name) VALUES (?, 'backstop')", id);
    return id;
  }

  private Connection begin() throws SQLException {
    Connection c = dataSource.getConnection();
    c.setAutoCommit(false);
    c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
    return c;
  }

  private UUID commitInsert(UUID dataset, Polygon geom) throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection c = begin()) {
      insert(c, dataset, id, geom, null);
      try {
        c.commit();
      } catch (SQLException e) {
        c.rollback();
        throw e;
      }
    }
    return id;
  }

  private static void insert(
      Connection c, UUID dataset, UUID id, Polygon geom, @Nullable UUID parent)
      throws SQLException {
    update(
        c,
        "INSERT INTO parcel (id, dataset_id, name, geom, version, status, parent_id)"
            + " VALUES (?, ?, 'P', ST_GeomFromText(?, 3812), 1, 'active', ?)",
        id,
        dataset,
        geom.toText(),
        parent);
  }

  private static void update(Connection c, String sql, @Nullable Object... args)
      throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static void setConstraintsImmediate(Connection c) throws SQLException {
    try (Statement s = c.createStatement()) {
      s.execute("SET CONSTRAINTS ALL IMMEDIATE");
    }
  }

  private long rows(UUID dataset) {
    Long n =
        jdbc.queryForObject(
            "SELECT count(*) FROM parcel WHERE dataset_id = ?", Long.class, dataset);
    return n == null ? -1 : n;
  }

  /** Independent check (from geom, not geom_mm): active pairs whose interiors intersect. */
  private long activeOverlapPairs(UUID dataset) {
    Long n =
        jdbc.queryForObject(
            """
            SELECT count(*) FROM parcel a JOIN parcel b
                ON a.dataset_id = b.dataset_id AND a.id < b.id
             WHERE a.dataset_id = ? AND a.status = 'active' AND b.status = 'active'
               AND ST_Intersects(mm(a.geom), mm(b.geom)) AND NOT ST_Touches(mm(a.geom), mm(b.geom))
            """
                .replace("mm(a.geom)", MM.formatted("a.geom"))
                .replace("mm(b.geom)", MM.formatted("b.geom")),
            Long.class,
            dataset);
    return n == null ? -1 : n;
  }
}
