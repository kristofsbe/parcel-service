package be.kristofs.parcels.app.api;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import be.kristofs.parcels.core.geometry.CanonicalGrid;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Proj4J against the shared fixtures' WGS84 round trip ({@code roundtrip.json}, {@code grid.json}
 * {@code wgs84.crossEngine}): the grid point is exact after projecting back, the degrees are within
 * 2e-9 of the expected value on each axis, and the expected value projects back to the grid point
 * too. Plus a seeded property: toGrid(fromGrid(p)) == p for random grid points in the extent.
 */
class GridProjectionTest {

  private static final Path FIXTURES =
      Path.of(System.getProperty("fixtures.dir", "../fixtures"))
          .resolve("parcel-editor/v0.1.2/fixtures");

  /** {@code grid.json} {@code wgs84.crossEngine.toleranceDeg}. */
  private static final double TOLERANCE_DEG = 2e-9;

  private static final int POINTS_PER_SEED = 10_000;

  record Case(String id, long x, long y, double lon, double lat) {
    @Override
    public String toString() {
      return id;
    }
  }

  static List<Case> roundtripCases() throws IOException {
    JsonNode root =
        JsonMapper.shared().readTree(Files.readString(FIXTURES.resolve("roundtrip.json")));
    List<Case> cases = new ArrayList<>();
    for (JsonNode c : root.get("cases")) {
      JsonNode grid = c.get("input").get("grid");
      JsonNode lonLat = c.get("expected").get("lonLat");
      cases.add(
          new Case(
              c.get("id").stringValue(),
              grid.get(0).longValue(),
              grid.get(1).longValue(),
              lonLat.get(0).doubleValue(),
              lonLat.get(1).doubleValue()));
    }
    return cases;
  }

  @Test
  void theFixtureFileHasAllNineCases() throws IOException {
    assertThat(roundtripCases()).hasSize(9);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("roundtripCases")
  void roundtripCase(Case c) {
    BigDecimal[] lonLat =
        requireNonNull(GridProjection.fromGrid(GeoMapper.metres(c.x()), GeoMapper.metres(c.y())));
    assertThat(lonLat).as(c.id()).isNotNull().hasSize(2);
    double lon = lonLat[0].doubleValue();
    double lat = lonLat[1].doubleValue();
    System.out.printf(
        "roundtrip %s: lon %s (expected %s, diff %.1e) lat %s (expected %s, diff %.1e)%n",
        c.id(), lonLat[0], c.lon(), lon - c.lon(), lonLat[1], c.lat(), lat - c.lat());

    assertThat(Math.abs(lon - c.lon()))
        .as(c.id() + " longitude")
        .isLessThanOrEqualTo(TOLERANCE_DEG);
    assertThat(Math.abs(lat - c.lat())).as(c.id() + " latitude").isLessThanOrEqualTo(TOLERANCE_DEG);
    assertThat(GridProjection.toGridMm(lon, lat))
        .as(c.id() + ": own WGS84 value back to the grid")
        .containsExactly(c.x(), c.y());
    assertThat(GridProjection.toGridMm(c.lon(), c.lat()))
        .as(c.id() + ": expected WGS84 value back to the grid")
        .containsExactly(c.x(), c.y());
    assertThat(lonLat[0].scale()).isEqualTo(GridProjection.DECIMALS);
  }

  /** Seeds 1-4 in every run (CI included); each checks {@value #POINTS_PER_SEED} points. */
  @ParameterizedTest(name = "seed {0}")
  @ValueSource(longs = {1, 2, 3, 4})
  void everyGridPointInTheExtentSurvivesTheRoundTrip(long seed) {
    SplittableRandom random = new SplittableRandom(seed);
    for (int i = 0; i < POINTS_PER_SEED; i++) {
      long x = random.nextLong(CanonicalGrid.MIN_X_MM, CanonicalGrid.MAX_X_MM + 1);
      long y = random.nextLong(CanonicalGrid.MIN_Y_MM, CanonicalGrid.MAX_Y_MM + 1);
      String wkt = "POINT (" + GeoMapper.metres(x) + " " + GeoMapper.metres(y) + ")";
      BigDecimal[] lonLat =
          requireNonNull(GridProjection.fromGrid(GeoMapper.metres(x), GeoMapper.metres(y)));
      assertThat(lonLat).as("seed %d case %d %s", seed, i, wkt).isNotNull();
      long[] back = GridProjection.toGridMm(lonLat[0].doubleValue(), lonLat[1].doubleValue());
      assertThat(back)
          .as("seed %d case %d %s via %s %s", seed, i, wkt, lonLat[0], lonLat[1])
          .containsExactly(x, y);
    }
  }

  @Test
  void extentCornersAndUnprojectableInput() {
    Stream.of(
            new long[] {CanonicalGrid.MIN_X_MM, CanonicalGrid.MIN_Y_MM},
            new long[] {CanonicalGrid.MAX_X_MM, CanonicalGrid.MAX_Y_MM},
            new long[] {CanonicalGrid.MIN_X_MM, CanonicalGrid.MAX_Y_MM},
            new long[] {CanonicalGrid.MAX_X_MM, CanonicalGrid.MIN_Y_MM})
        .forEach(p -> {
          BigDecimal[] lonLat =
              requireNonNull(
                  GridProjection.fromGrid(GeoMapper.metres(p[0]), GeoMapper.metres(p[1])));
          assertThat(lonLat).isNotNull();
          assertThat(GridProjection.toGridMm(lonLat[0].doubleValue(), lonLat[1].doubleValue()))
              .containsExactly(p[0], p[1]);
        });
    assertThat(GridProjection.toGridMm(Double.NaN, 50)).isNull();
    assertThat(GridProjection.toGridMm(4, Double.POSITIVE_INFINITY)).isNull();
  }
}
