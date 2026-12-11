package be.kristofs.parcels.adapters.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import be.kristofs.parcels.core.geometry.CanonicalGrid;
import be.kristofs.parcels.core.parcel.ParcelStatus;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.PrecisionModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Spike 8: one EPSG:3812 polygon through JPA and back, checked against PostGIS by native SQL. Every
 * repository call commits on its own (no test transaction), so the read really hits the database.
 */
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(PostgisContainerConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ParcelRoundTripIT {

  /** A convex pentagon near the Lambert 2008 origin, with millimetre decimals. */
  private static final String WKT =
      "POLYGON((650000 670000,650030.25 670000.125,650035.5 670020.75,"
          + "650015.125 670032.001,649998.999 670018.5,650000 670000))";

  /** Shoelace by hand, origin shifted to the first vertex: 1757.287251 / 2. */
  private static final double AREA_M2 = 878.6436255;

  @Autowired DatasetRepository datasets;
  @Autowired ParcelRepository parcels;
  @Autowired JdbcTemplate jdbc;

  private final UUID datasetId = UUID.randomUUID();

  @BeforeEach
  void createDataset() {
    datasets.save(new DatasetEntity(datasetId, "spike-8"));
  }

  @Test
  void polygonRoundTripsExactlyThroughJpa() {
    Polygon written = pentagon(CanonicalGrid.FACTORY);
    assertThat(CanonicalGrid.isOnGrid(written)).isTrue();
    UUID id = UUID.randomUUID();

    parcels.save(new ParcelEntity(id, datasetId, "P-1", written, null));
    ParcelEntity read = parcels.findById(id).orElseThrow();

    assertThat((Object) read.getGeom()).isNotSameAs(written);
    assertThat(read.getGeom().getSRID()).isEqualTo(CanonicalGrid.SRID);
    assertThat(read.getGeom().equalsExact(written)).isTrue();
    assertThat(read.getGeom().getCoordinates()).isEqualTo(written.getCoordinates());
    assertThat(CanonicalGrid.isOnGrid(read.getGeom())).isTrue();
    assertThat(read.getGeom().getArea()).isCloseTo(AREA_M2, within(1e-6));
    assertThat(read.getVersion()).isEqualTo(ParcelEntity.FIRST_VERSION);
    assertThat(read.getStatus()).isEqualTo(ParcelStatus.ACTIVE);
    assertThat(read.getDatasetId()).isEqualTo(datasetId);
  }

  @Test
  void nativeSqlSeesTheSameShape() {
    UUID id = UUID.randomUUID();
    parcels.save(new ParcelEntity(id, datasetId, "P-2", pentagon(CanonicalGrid.FACTORY), null));

    Map<String, @Nullable Object> row =
        jdbc.queryForMap(
            """
            SELECT ST_AsText(geom) AS wkt, ST_SRID(geom) AS srid, ST_Area(geom) AS area,
                   GeometryType(geom) AS type, ST_IsValid(geom) AS valid, version, status
              FROM parcel WHERE id = ?
            """,
            id);

    assertThat(row.get("wkt")).isEqualTo(WKT);
    assertThat(row.get("srid")).isEqualTo(CanonicalGrid.SRID);
    assertThat((Double) row.get("area")).isCloseTo(AREA_M2, within(1e-6));
    assertThat(row.get("type")).isEqualTo("POLYGON");
    assertThat(row.get("valid")).isEqualTo(true);
    assertThat(row.get("version")).isEqualTo(1L);
    assertThat(row.get("status")).isEqualTo("active");
  }

  @Test
  void imageIsPostgres18WithPostgis36() {
    assertThat(jdbc.queryForObject("SHOW server_version", String.class)).startsWith("18.");
    assertThat(jdbc.queryForObject("SELECT postgis_lib_version()", String.class))
        .startsWith("3.6.");
  }

  @Test
  void databaseRejectsSelfIntersectingPolygon() {
    // Lopsided bowtie: non-zero area, so only the validity check can reject it.
    Polygon bowtie =
        CanonicalGrid.FACTORY.createPolygon(
            new Coordinate[] {
              new Coordinate(650000, 670000),
              new Coordinate(650010, 670010),
              new Coordinate(650010, 670000),
              new Coordinate(650000, 670020),
              new Coordinate(650000, 670000)
            });

    assertThatThrownBy(
            () -> parcels.save(new ParcelEntity(UUID.randomUUID(), datasetId, "bad", bowtie, null)))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("parcel_geom_valid");
  }

  @Test
  void databaseRejectsRingThatTouchesItselfExactlyInMillimetres() {
    // fixtures validate.json/exact-long-edge-touch: valid for GEOS in metres, invalid on the grid.
    String wkt =
        "POLYGON((510000 510000, 799999.971 739999.977, 799999.971 749999.977,"
            + " 655000.029 625000.023, 510000 520000, 510000 510000))";
    assertThat(
            jdbc.queryForObject("SELECT ST_IsValid(ST_GeomFromText(?, 3812))", Boolean.class, wkt))
        .isTrue();

    assertThatThrownBy(() ->
            jdbc.update(
                "INSERT INTO parcel (id, dataset_id, name, geom, version, status)"
                    + " VALUES (?, ?, 'touch', ST_GeomFromText(?, 3812), 1, 'active')",
                UUID.randomUUID(),
                datasetId,
                wkt))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("parcel_geom_valid_on_grid");
  }

  @Test
  void databaseRejectsOtherSrid() {
    Polygon wgs84 = pentagon(new GeometryFactory(new PrecisionModel(), 4326));

    assertThatThrownBy(
            () -> parcels.save(new ParcelEntity(UUID.randomUUID(), datasetId, "bad", wgs84, null)))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("SRID");
  }

  private static Polygon pentagon(GeometryFactory factory) {
    return factory.createPolygon(
        new Coordinate[] {
          new Coordinate(650000.000, 670000.000),
          new Coordinate(650030.250, 670000.125),
          new Coordinate(650035.500, 670020.750),
          new Coordinate(650015.125, 670032.001),
          new Coordinate(649998.999, 670018.500),
          new Coordinate(650000.000, 670000.000)
        });
  }
}
