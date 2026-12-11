package be.kristofs.parcels.app.differential;

import static org.assertj.core.api.Assertions.assertThat;

import be.kristofs.parcels.app.differential.Differential.Outcome;
import be.kristofs.parcels.app.differential.Differential.Row;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.flywaydb.core.Flyway;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Client, server and database agree: parcel-geom's published {@code results.json} vs core (JTS) vs
 * PostGIS on validity, area and split, over every validate, cut, split-plan and neighbour-cut case
 * of the pinned fixture release (ADR-012), plus the polyline cases of {@code fixtures/extra}
 * against their hand-worked values (ADR-017). Writes {@code target/differential/differential.json}
 * and {@code differential.md}; fails on any disagreement not in {@link #ALLOWLIST}.
 */
class DifferentialIT {

  /**
   * Reasoned exceptions, keyed {@code file/id/aspect} (aspect: validity, area or split); only the
   * named problem is excused. An entry that no longer matches a disagreement fails the test.
   */
  static final Map<String, Differential.Allowed> ALLOWLIST =
      Map.of(
          "validate.json/exact-long-edge-touch/validity",
          new Differential.Allowed(
              "PostGIS ST_IsValid on metre doubles is true, fixture jtsValid false",
              "the ring touches itself exactly at (655000029, 625000023) on a 290 km edge; as"
                  + " EPSG:3812 metre doubles that vertex is a hair off the edge, so"
                  + " ST_IsValid(geom) says valid. On geom_mm (exact) PostGIS says Ring"
                  + " Self-intersection, as core and parcel-geom do. The service refuses the ring"
                  + " in core before any write; the column check parcel_geom_valid, which runs on"
                  + " metres, would not (ADR-005, ADR-012)."));

  static final Path OUT = Path.of("target", "differential");

  private static @Nullable PostgreSQLContainer container;
  private static @Nullable Connection connection;
  private static @Nullable Postgis postgis;
  private static @Nullable Corpus corpus;

  @BeforeAll
  static void start() throws SQLException {
    corpus = Corpus.load(Corpus.repoRoot());
    String image =
        Objects.requireNonNull(
            System.getProperty("postgis.image"),
            "system property postgis.image is not set; run the ITs through Maven (failsafe)");
    PostgreSQLContainer pg =
        new PostgreSQLContainer(DockerImageName.parse(image).asCompatibleSubstituteFor("postgres"));
    pg.start();
    container = pg;
    Flyway.configure()
        .dataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())
        .load()
        .migrate();
    connection = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
    postgis = new Postgis(connection);
  }

  @AfterAll
  static void stop() throws SQLException {
    if (connection != null) {
      connection.close();
    }
    if (container != null) {
      container.stop();
    }
  }

  @Test
  void clientServerAndDatabaseAgree() throws SQLException {
    Postgis pg = Objects.requireNonNull(postgis);
    Corpus c = Objects.requireNonNull(corpus);
    Outcome o =
        new Differential(pg, ALLOWLIST)
            .run(c.results(), c.cases(), Corpus.extra(Corpus.repoRoot()));
    String version = pg.postgisVersion();
    Report.write(OUT, o, c, version, pg.serverVersion(), pg.mmExpression(), ALLOWLIST);
    System.out.println("differential: wrote " + OUT.toAbsolutePath());

    // PostGIS really ran, on the pinned image.
    assertThat(version).startsWith("POSTGIS=\"3.6");
    assertThat(pg.mmExpression()).contains("st_snaptogrid").contains("1000");

    // No case silently skipped: every case of every file is compared or listed as skipped.
    assertThat(o.structural()).as("corpus structure").isEmpty();
    Map<String, Report.FileCounts> counts = Report.counts(o);
    assertThat(counts.keySet())
        .containsExactlyInAnyOrder(
            "validate.json",
            "cut.json",
            "split-plan.json",
            "neighbour-cut.json",
            "divide.json",
            "roundtrip.json",
            "extra/cut.json",
            "extra/split-plan.json");
    counts.forEach((file, n) ->
        assertThat(n.compared() + n.skipped())
            .as("compared + skipped cases of %s", file)
            .isEqualTo(n.cases()));
    assertThat(counts)
        .extractingByKeys(
            "validate.json",
            "cut.json",
            "split-plan.json",
            "neighbour-cut.json",
            "divide.json",
            "roundtrip.json",
            "extra/cut.json",
            "extra/split-plan.json")
        .extracting(n -> n.compared() + "/" + n.skipped())
        .containsExactly("31/0", "39/0", "20/0", "15/0", "0/10", "0/9", "14/0", "5/0");
    // Every accepted split was also compared with the JTS polygonize oracle.
    assertThat(o.stats().polygonizeCompared).isEqualTo(o.stats().splitCompared);

    // Every allowlist entry still matches a disagreement.
    for (String key : ALLOWLIST.keySet()) {
      assertThat(o.rows())
          .as("allowlist entry %s matches a disagreement", key)
          .anyMatch(r -> verdict(r, key).equals(Differential.ALLOWLISTED));
    }
    List<String> disagreements = Report.disagreements(o);
    assertThat(disagreements)
        .as("disagreements (details in %s)", OUT.resolve("differential.json"))
        .isEmpty();
  }

  /**
   * Non-vacuity: a results.json with a wrong area, two wrong reasons (one a parcel rule, one a cut
   * reason PostGIS checks), a moved piece vertex and a wrong neighbour flag (in memory, after the
   * pin check) is reported on exactly those cases, with readable messages.
   */
  @Test
  void aCorruptedResultsEntryIsReported() throws SQLException {
    Corpus c = Objects.requireNonNull(corpus);
    JsonNode bad = c.results().deepCopy();
    ObjectNode square = (ObjectNode) entry(bad, "validate", "square-ccw");
    square.put("area2Mm2", "20000000002");
    ObjectNode bowtie = (ObjectNode) entry(bad, "validate", "bowtie");
    bowtie.put("reason", "out-of-extent");
    ObjectNode plan = (ObjectNode) entry(bad, "split-plan", "two-crossing-lines");
    ArrayNode vertex = (ArrayNode) plan.path("pieces").get(0).path("ring").get(1);
    vertex.set(0, vertex.get(0).longValue() + 1);
    ObjectNode misses = (ObjectNode) entry(bad, "cut", "square-misses");
    misses.put("reason", "cut-endpoint-inside");
    ObjectNode neighbour =
        (ObjectNode)
            entry(bad, "neighbour-cut", "shared-vertical-edge-off-grid").path("neighbours").get(0);
    neighbour.put("changed", false);

    Map<String, JsonNode> extra = Corpus.extra(Corpus.repoRoot());
    JsonNode extraCut = Objects.requireNonNull(extra.get("extra/cut.json"));
    ObjectNode bend = (ObjectNode) extraCase(extraCut, "polyline-bend-inside-square");
    ((ArrayNode) bend.path("expected").path("pieceAreas2Mm2")).set(0, "7500000002");
    ObjectNode closed = (ObjectNode) extraCase(extraCut, "polyline-closed");
    ((ObjectNode) closed.path("expected")).put("reason", "cut-misses-parcel");

    Outcome o =
        new Differential(Objects.requireNonNull(postgis), ALLOWLIST).run(bad, c.cases(), extra);
    List<String> disagreements = Report.disagreements(o);
    System.out.println("differential (corrupted copy):\n  " + String.join("\n  ", disagreements));

    assertThat(disagreements)
        .anyMatch(d ->
            d.startsWith(
                "validate.json square-ccw area: ring: results.json 20000000002, core"
                    + " 20000000000"))
        .anyMatch(
            d -> d.startsWith("validate.json bowtie validity: results.json refused: out-of-extent"))
        .anyMatch(
            d -> d.startsWith("validate.json bowtie validity: PostGIS does not show out-of-extent"))
        .anyMatch(d -> d.startsWith("split-plan.json two-crossing-lines split: piece rings"))
        .anyMatch(d ->
            d.startsWith("cut.json square-misses validity: PostGIS does not show cut-endpoint"))
        .anyMatch(d ->
            d.equals(
                "neighbour-cut.json shared-vertical-edge-off-grid split: neighbour b changed:"
                    + " results.json false, core true"))
        .anyMatch(d ->
            d.startsWith(
                "extra/cut.json polyline-bend-inside-square split: pieces: fixture 2 with doubled"
                    + " areas [7500000002, 12500000000], core 2 with [7500000000, 12500000000]"))
        .anyMatch(d ->
            d.startsWith(
                "extra/cut.json polyline-closed validity: fixture refused: cut-misses-parcel, core"
                    + " refused: cut-self-intersects"))
        .anyMatch(d ->
            d.startsWith(
                "extra/cut.json polyline-closed validity: PostGIS does not show cut-misses-parcel"))
        .allMatch(d ->
            d.startsWith("validate.json square-ccw ")
                || d.startsWith("validate.json bowtie ")
                || d.startsWith("split-plan.json two-crossing-lines ")
                || d.startsWith("cut.json square-misses ")
                || d.startsWith("neighbour-cut.json shared-vertical-edge-off-grid ")
                || d.startsWith("extra/cut.json polyline-bend-inside-square ")
                || d.startsWith("extra/cut.json polyline-closed "));
  }

  private static JsonNode extraCase(JsonNode doc, String id) {
    for (JsonNode c : doc.path("cases").values()) {
      if (c.path("id").asString().equals(id)) {
        return c;
      }
    }
    throw new IllegalArgumentException(id);
  }

  private static JsonNode entry(JsonNode results, String category, String id) {
    for (JsonNode r : results.path("results").path(category).values()) {
      if (r.path("id").asString().equals(id)) {
        return r;
      }
    }
    throw new IllegalArgumentException(category + "/" + id);
  }

  private static String verdict(Row r, String key) {
    String[] parts = key.split("/", -1);
    if (parts.length != 3 || !r.file().equals(parts[0]) || !r.id().equals(parts[1])) {
      return "";
    }
    return switch (parts[2]) {
      case "validity" -> r.validity().verdict();
      case "area" -> r.area().verdict();
      case "split" -> r.split().verdict();
      default -> "";
    };
  }
}
