package be.kristofs.parcels.adapters.persistence;

import static be.kristofs.parcels.adapters.persistence.Shapes.X0;
import static be.kristofs.parcels.adapters.persistence.Shapes.Y0;
import static be.kristofs.parcels.adapters.persistence.Shapes.polygon;
import static be.kristofs.parcels.adapters.persistence.Shapes.rect;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import be.kristofs.parcels.core.geometry.CanonicalGrid;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.Polygonal;
import org.locationtech.jts.geom.PrecisionModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** The overlap query: interiors intersect, active parcels of one dataset, shared area returned. */
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({PostgisContainerConfig.class, DatasetLock.class, ParcelStore.class, OverlapQuery.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OverlapQueryIT {

  @Autowired DatasetLock lock;
  @Autowired ParcelStore store;
  @Autowired OverlapQuery overlaps;
  @Autowired DatasetRepository datasets;
  @Autowired PlatformTransactionManager transactionManager;

  private final UUID datasetId = UUID.randomUUID();
  private TransactionTemplate tx;
  private UUID square;

  @BeforeEach
  void setUp() {
    tx = new TransactionTemplate(transactionManager);
    datasets.save(new DatasetEntity(datasetId, "overlap"));
    square = insert(datasetId, rect(0, 0, 10, 10));
  }

  @Test
  void splitPrefilterKeepsTheOneMillimetreMarginAndExcludesDistantParcels() {
    UUID near = insert(datasetId, rect(10.001, 0, 20, 10));
    insert(datasetId, rect(100, 100, 110, 110));
    Envelope bounds = rect(0, 0, 10, 10).getEnvelopeInternal();
    bounds.expandBy(0.001);
    assertThat(store.findActiveInBounds(datasetId, bounds))
        .extracting(StoredParcel::id)
        .containsExactlyInAnyOrder(square, near);
  }

  static Stream<Arguments> conflicting() {
    return Stream.of(
        Arguments.of("partial overlap", rect(5, 5, 15, 15), 25.0),
        Arguments.of("contained", rect(2, 2, 8, 8), 36.0),
        Arguments.of("contains", rect(-5, -5, 15, 15), 100.0),
        Arguments.of("equal", rect(0, 0, 10, 10), 100.0),
        Arguments.of("thin sliver", rect(9.999, 0, 20, 10), 0.01));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("conflicting")
  void reportsSharedInteriorArea(String name, Polygon candidate, double area) {
    List<OverlapConflict> conflicts = conflicts(candidate, List.of());

    assertThat(conflicts)
        .singleElement()
        .satisfies(c -> assertThat(c.parcelId()).isEqualTo(square));
    OverlapConflict conflict = conflicts.getFirst();
    assertThat(conflict.overlapAreaM2()).isCloseTo(area, within(1e-6));
    assertThat(conflict.overlap().getArea()).isCloseTo(area, within(1e-6));
    assertThat(conflict.overlap().getGeometryType()).isEqualTo("Polygon");
    assertThat(conflict.overlap().getSRID()).isEqualTo(CanonicalGrid.SRID);
    // Computed in millimetres and scaled back: equal up to floating noise.
    assertThat(
            conflict.overlap().symDifference(candidate.intersection(rect(0, 0, 10, 10))).getArea())
        .isLessThan(1e-6);
  }

  static Stream<Arguments> touching() {
    return Stream.of(
        Arguments.of("shared edge", rect(10, 0, 20, 10)),
        Arguments.of("partly shared edge", rect(10, 5, 20, 15)),
        Arguments.of("shared corner", rect(10, 10, 20, 20)),
        Arguments.of("apart", rect(11, 0, 20, 10)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("touching")
  void touchingIsNotAConflict(String name, Polygon candidate) {
    assertThat(conflicts(candidate, List.of())).isEmpty();
  }

  /** k = 1 and 3 are among the 432 of 999 points that metre doubles misjudge (ADR-005). */
  @ParameterizedTest(name = "k={0} tee on left={1}")
  @CsvSource({"1,false", "3,false", "1,true", "3,true", "429,false", "429,true", "998,false"})
  void tJunctionOnASlantedEdgeIsNotAConflict(int k, boolean teeOnLeft) {
    UUID dataset = UUID.randomUUID();
    datasets.save(new DatasetEntity(dataset, "tee"));
    Polygon[] shapes = Shapes.tJunction(k, teeOnLeft);
    insert(dataset, shapes[0]);

    List<OverlapConflict> conflicts =
        tx.execute(status -> overlaps.conflicts(dataset, shapes[1], List.of()));

    assertThat(conflicts).isEmpty();
    // And the same pair with a real 1 mm push into the neighbour is caught.
    Polygon pushed = Shapes.polygon(-0.001, 0, 10, 0, 10, 7, 2.999, 7);
    List<OverlapConflict> pushedConflicts =
        tx.execute(status -> overlaps.conflicts(dataset, pushed, List.of()));
    assertThat(pushedConflicts).hasSize(1);
  }

  @Test
  void oneSquareMillimetreAtACornerIsAConflictInMetres() {
    List<OverlapConflict> conflicts = conflicts(rect(9.999, 9.999, 20, 20), List.of());

    assertThat(conflicts)
        .singleElement()
        .satisfies(c -> assertThat(c.parcelId()).isEqualTo(square));
    OverlapConflict c = conflicts.getFirst();
    assertThat(c.overlapAreaM2()).isCloseTo(1e-6, within(1e-12));
    assertThat(c.overlap().getGeometryType()).isEqualTo("Polygon");
    assertThat(c.overlap().getEnvelopeInternal().getMinX()).isCloseTo(X0 + 9.999, within(1e-6));
    assertThat(c.overlap().getEnvelopeInternal().getMaxY()).isCloseTo(Y0 + 10, within(1e-6));
  }

  @Test
  void sharedSlantedEdgeOffTheDoubleGridIsNotAConflict() {
    UUID dataset = UUID.randomUUID();
    datasets.save(new DatasetEntity(dataset, "slant"));
    insert(dataset, polygon(0, 0, 3.001, 7.003, -5, 7.003, -5, 0));

    List<OverlapConflict> conflicts =
        tx.execute(status ->
            overlaps.conflicts(dataset, polygon(0, 0, 10, 0, 10, 7.003, 3.001, 7.003), List.of()));

    assertThat(conflicts).isEmpty();
  }

  /**
   * The candidate overlaps the square in a 2 x 2 block and also touches its left edge along a
   * separate segment, so the raw intersection is a GeometryCollection of a polygon and a line. Only
   * the polygonal part comes back (the contract allows Polygon or MultiPolygon), in metres.
   */
  @Test
  void overlapIsPolygonalOnlyWhenTheIntersectionAlsoHasALine() {
    Polygon hook = polygon(-5, 0, 0, 0, 0, 5, -2, 5, -2, 12, 8, 12, 8, 8, 12, 8, 12, 14, -5, 14);

    List<OverlapConflict> conflicts = conflicts(hook, List.of());

    assertThat(conflicts)
        .singleElement()
        .satisfies(c -> assertThat(c.parcelId()).isEqualTo(square));
    OverlapConflict c = conflicts.getFirst();
    assertThat((Object) c.overlap()).isInstanceOf(Polygonal.class);
    assertThat(c.overlap().getNumGeometries()).isEqualTo(1);
    assertThat(c.overlapAreaM2()).isCloseTo(4.0, within(1e-9));
    assertThat(c.overlap().getArea()).isCloseTo(4.0, within(1e-6));
    Envelope e = c.overlap().getEnvelopeInternal();
    assertThat(e.getMinX()).isCloseTo(X0 + 8, within(1e-6));
    assertThat(e.getMaxX()).isCloseTo(X0 + 10, within(1e-6));
    assertThat(e.getMinY()).isCloseTo(Y0 + 8, within(1e-6));
    assertThat(e.getMaxY()).isCloseTo(Y0 + 10, within(1e-6));
  }

  @Test
  void twoSeparateOverlapsComeBackAsOneMultiPolygon() {
    UUID wide = insert(datasetId, rect(20, 0, 50, 10));
    // A comb whose two teeth reach into the wide parcel; the bridge stays above it.
    Polygon comb = polygon(20, 5, 30, 5, 30, 12, 40, 12, 40, 5, 50, 5, 50, 15, 20, 15);

    List<OverlapConflict> conflicts = conflicts(comb, List.of());

    assertThat(conflicts).singleElement().satisfies(c -> assertThat(c.parcelId()).isEqualTo(wide));
    assertThat(conflicts.getFirst().overlap().getGeometryType()).isEqualTo("MultiPolygon");
    assertThat(conflicts.getFirst().overlapAreaM2()).isCloseTo(100.0, within(1e-6));
  }

  @Test
  void severalConflictsAreOrderedById() {
    UUID b = insert(datasetId, rect(10, 0, 20, 10));
    UUID c = insert(datasetId, rect(20, 0, 30, 10));

    List<UUID> ids =
        conflicts(rect(5, 5, 25, 6), List.of()).stream().map(OverlapConflict::parcelId).toList();

    // PostgreSQL orders uuid bytewise, which is the order of the lower-case text form.
    assertThat(ids)
        .containsExactlyElementsOf(
            Stream.of(square, b, c).sorted(Comparator.comparing(UUID::toString)).toList());
  }

  @Test
  void ignoresRetiredParcelsOtherDatasetsAndExcludedIds() {
    UUID other = UUID.randomUUID();
    datasets.save(new DatasetEntity(other, "other"));
    insert(other, rect(0, 0, 10, 10));
    tx.executeWithoutResult(status -> store.retire(lock.lock(datasetId), square));

    assertThat(conflicts(rect(0, 0, 10, 10), List.of())).isEmpty();

    UUID active = insert(datasetId, rect(0, 0, 10, 10));
    assertThat(conflicts(rect(0, 0, 10, 10), List.of(active))).isEmpty();
    assertThat(conflicts(rect(0, 0, 10, 10), List.of(UUID.randomUUID()))).hasSize(1);
  }

  @Test
  void rejectsOtherSrid() {
    Polygon wgs84 =
        new GeometryFactory(new PrecisionModel(), 4326)
            .createPolygon(rect(0, 0, 1, 1).getCoordinates());

    assertThatThrownBy(() -> conflicts(wgs84, List.of()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("SRID");
  }

  private List<OverlapConflict> conflicts(Polygon candidate, Collection<UUID> exclude) {
    List<OverlapConflict> result =
        tx.execute(status -> overlaps.conflicts(datasetId, candidate, exclude));
    assertThat(result).isNotNull();
    return result;
  }

  private UUID insert(UUID dataset, Polygon geom) {
    UUID id = UUID.randomUUID();
    tx.executeWithoutResult(status ->
        store.insert(lock.lock(dataset), id, new ParcelFields(geom, "P", null, null), null));
    return id;
  }
}
