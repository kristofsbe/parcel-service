package be.kristofs.parcels.app.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tries to break the REST API (real HTTP, real PostGIS): If-Match forms, body shapes the database
 * cannot store, geometry edge cases, a split refused because of a third parcel, a split racing a
 * neighbour's replace, the content of overlap conflicts and the WGS84 round trip down to the stored
 * bytes. Every response of a declared operation is checked against the contract and every problem
 * body with {@link ApiContractIT#problemViolations}; the state is read back with independent SQL.
 *
 * <p>Same context configuration as {@link ApiContractIT}, so both share one application and one
 * database; each test works in its own dataset.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties =
        "parcel-service.cors.allowed-origins=http://localhost:5173,http://editor.example.test")
@Import(ApiTestConfig.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApiAdversarialIT {

  private static final String DATASETS = "/datasets";
  private static final String PARCELS = "/datasets/{datasetId}/parcels";
  private static final String PARCEL = "/datasets/{datasetId}/parcels/{parcelId}";
  private static final String SPLIT = "/datasets/{datasetId}/parcels/{parcelId}/split";
  private static final String LAMBERT = "?crs=EPSG:3812";
  private static final String JSON = "application/json";

  @Value("${local.server.port}")
  int port;

  @Autowired JdbcTemplate sql;

  private final HttpClient http = HttpClient.newHttpClient();
  private final JsonMapper json = JsonMapper.shared();
  private final List<String> violations = new ArrayList<>();
  private ContractValidator contract;
  private String dataset = "";

  @BeforeAll
  void loadContract() throws IOException {
    contract = new ContractValidator(Path.of("../contracts/openapi.yaml"));
  }

  @BeforeEach
  void freshDataset() throws Exception {
    violations.clear();
    dataset = newDataset();
  }

  private String newDataset() throws IOException, InterruptedException {
    Reply created = call("POST", DATASETS, DATASETS, "{'name':'adversarial'}", JSON);
    assertThat(created.status()).isEqualTo(201);
    return created.body().get("id").stringValue();
  }

  @AfterEach
  void everyResponseConformed() {
    assertThat(violations).as("contract and problem violations").isEmpty();
  }

  // ---- helpers ----

  record Reply(int status, HttpResponse<String> raw, JsonNode body) {
    String header(String name) {
      return raw.headers().firstValue(name).orElse("");
    }

    String code() {
      return body.path("reasons").path(0).path("code").stringValue("");
    }
  }

  private Reply call(
      String method,
      @Nullable String template,
      String path,
      @Nullable String body,
      @Nullable String contentType,
      String... headers)
      throws IOException, InterruptedException {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body.replace('\'', '"')));
    if (contentType != null) {
      request.header("Content-Type", contentType);
    }
    for (int i = 0; i < headers.length; i += 2) {
      request.header(headers[i], headers[i + 1]);
    }
    HttpResponse<String> response =
        http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    String where = method + " " + path + " -> " + response.statusCode() + ": ";
    if (template != null) {
      synchronized (violations) {
        contract.violations(method, template, response).forEach(v -> violations.add(where + v));
      }
    }
    JsonNode parsed;
    try {
      parsed = response.body().isEmpty() ? json.missingNode() : json.readTree(response.body());
    } catch (JacksonException notJson) {
      parsed = json.missingNode();
    }
    if (response
        .headers()
        .firstValue("Content-Type")
        .orElse("")
        .startsWith("application/problem+json")) {
      List<String> problems = ApiContractIT.problemViolations(response.statusCode(), parsed);
      synchronized (violations) {
        problems.forEach(v -> violations.add(where + v));
      }
    } else if (response.statusCode() >= 400) {
      synchronized (violations) {
        violations.add(where + "an error without application/problem+json");
      }
    }
    return new Reply(response.statusCode(), response, parsed);
  }

  private String parcels() {
    return "/datasets/" + dataset + "/parcels";
  }

  private String parcel(String id) {
    return parcels() + "/" + id;
  }

  /** EPSG:3812 metres from offsets in metres to (650000, 670000), as exact decimals. */
  private static String m(double offset, double base) {
    return BigDecimal.valueOf(base)
        .add(BigDecimal.valueOf(offset))
        .stripTrailingZeros()
        .toPlainString();
  }

  /** A ring from offsets in metres to (650000, 670000); closed by the caller. */
  private static String ring(double... xy) {
    List<String> out = new ArrayList<>();
    for (int i = 0; i < xy.length; i += 2) {
      out.add("[" + m(xy[i], 650000) + "," + m(xy[i + 1], 670000) + "]");
    }
    return "[[" + String.join(",", out) + "]]";
  }

  private static String rect(double x1, double y1, double x2, double y2) {
    return ring(x1, y1, x2, y1, x2, y2, x1, y2, x1, y1);
  }

  private static String feature(String coordinates, String properties) {
    return "{'type':'Feature','geometry':{'type':'Polygon','coordinates':"
        + coordinates
        + "},'properties':"
        + properties
        + "}";
  }

  private static String named(String coordinates, String name) {
    return feature(coordinates, "{'name':'" + name + "'}");
  }

  private static String plan(double x1, double y1, double x2, double y2) {
    return "{'lines':[{'type':'LineString','coordinates':[["
        + m(x1, 650000)
        + ","
        + m(y1, 670000)
        + "],["
        + m(x2, 650000)
        + ","
        + m(y2, 670000)
        + "]]}]}";
  }

  private Reply create(String body) throws IOException, InterruptedException {
    return call("POST", PARCELS, parcels() + LAMBERT, body, JSON);
  }

  private String createId(String coordinates, String name)
      throws IOException, InterruptedException {
    Reply r = create(named(coordinates, name));
    assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
    return r.body().get("id").stringValue();
  }

  /** Every row of the dataset as the database has it: id, version, status and geometry bytes. */
  private List<String> rows() {
    return sql.query(
        "SELECT id || ' v' || version || ' ' || status || ' ' || encode(ST_AsBinary(geom), 'hex')"
            + " FROM parcel WHERE dataset_id = ?::uuid ORDER BY id",
        (rs, i) -> String.valueOf(rs.getString(1)),
        dataset);
  }

  private long version(String id) {
    Long v = sql.queryForObject("SELECT version FROM parcel WHERE id = ?::uuid", Long.class, id);
    return v == null ? -1 : v;
  }

  /** Active pairs of the dataset whose interiors intersect, by an independent self-join. */
  private int overlappingActivePairs() {
    Integer n =
        sql.queryForObject(
            "SELECT count(*) FROM parcel a JOIN parcel b ON a.dataset_id = b.dataset_id"
                + " AND a.id < b.id AND a.status = 'active' AND b.status = 'active'"
                + " AND ST_Intersects(a.geom_mm, b.geom_mm) AND NOT ST_Touches(a.geom_mm, b.geom_mm)"
                + " WHERE a.dataset_id = ?::uuid",
            Integer.class,
            dataset);
    return n == null ? -1 : n;
  }

  // ---- If-Match ----

  @Test
  void ifMatchIsOneStrongTagOnEveryWrite() throws Exception {
    String id = createId(rect(0, 0, 100, 100), "P");
    String body = named(rect(0, 0, 100, 100), "P");
    String cut = plan(-10, 50, 110, 50);
    List<String> before = rows();

    List<String> malformed =
        List.of(
            "W/\"1\"",
            "*",
            "\"1\", \"2\"",
            "\"01\"",
            "\"0\"",
            "\"-1\"",
            "1",
            "\"1 \"",
            "\"\"",
            "\"1",
            "\"+1\"",
            "\"0x1\"");
    for (String tag : malformed) {
      assertThat(call("PUT", PARCEL, parcel(id) + LAMBERT, body, JSON, "If-Match", tag).status())
          .as("PUT " + tag)
          .isEqualTo(400);
      assertThat(call("DELETE", PARCEL, parcel(id), null, null, "If-Match", tag).status())
          .as("DELETE " + tag)
          .isEqualTo(400);
      assertThat(
              call("POST", SPLIT, parcel(id) + "/split" + LAMBERT, cut, JSON, "If-Match", tag)
                  .status())
          .as("split " + tag)
          .isEqualTo(400);
    }
    // A well-formed tag that is not the current version, also one beyond a long: 412.
    for (String tag : List.of("\"2\"", "\"12345678901234567890\"")) {
      for (Reply r :
          List.of(
              call("PUT", PARCEL, parcel(id) + LAMBERT, body, JSON, "If-Match", tag),
              call("DELETE", PARCEL, parcel(id), null, null, "If-Match", tag),
              call("POST", SPLIT, parcel(id) + "/split" + LAMBERT, cut, JSON, "If-Match", tag))) {
        assertThat(r.status()).as(tag).isEqualTo(412);
        assertThat(r.body().get("currentVersion").longValue()).isEqualTo(1);
      }
    }
    assertThat(call("PUT", PARCEL, parcel(id) + LAMBERT, body, JSON).status()).isEqualTo(428);
    assertThat(call("DELETE", PARCEL, parcel(id), null, null).status()).isEqualTo(428);
    assertThat(call("POST", SPLIT, parcel(id) + "/split" + LAMBERT, cut, JSON).status())
        .isEqualTo(428);
    assertThat(rows()).as("nothing changed").isEqualTo(before);
    // Surrounding whitespace is not part of the tag.
    assertThat(
            call("PUT", PARCEL, parcel(id) + LAMBERT, body, JSON, "If-Match", " \"1\" ").status())
        .isEqualTo(200);
  }

  @Test
  void aReplaceAlwaysGetsANewVersionEvenWithIdenticalContent() throws Exception {
    String id = createId(rect(0, 0, 100, 100), "P");
    String same = named(rect(0, 0, 100, 100), "P");
    Reply first = call("PUT", PARCEL, parcel(id) + LAMBERT, same, JSON, "If-Match", "\"1\"");
    assertThat(first.status()).isEqualTo(200);
    assertThat(first.header("ETag")).isEqualTo("\"2\"");
    assertThat(first.body().get("properties").get("version").longValue()).isEqualTo(2);
    assertThat(version(id)).isEqualTo(2);
    // The old tag is now stale: a second client holding "1" cannot overwrite silently.
    assertThat(call("PUT", PARCEL, parcel(id) + LAMBERT, same, JSON, "If-Match", "\"1\"").status())
        .isEqualTo(412);
  }

  // ---- body shape vs geometry ----

  @Test
  void textAndNumbersTheDatabaseCannotStoreAreBadRequestsNotServerErrors() throws Exception {
    String square = rect(0, 0, 100, 100);
    for (String bad : List.of("a\\u0000b", "a\\ud800b")) {
      assertThat(create(feature(square, "{'name':'" + bad + "'}")).status())
          .as("name " + bad)
          .isEqualTo(400);
      assertThat(create(feature(square, "{'name':'P','description':'" + bad + "'}")).status())
          .as("description " + bad)
          .isEqualTo(400);
      assertThat(call("POST", DATASETS, DATASETS, "{'name':'" + bad + "'}", JSON).status())
          .as("dataset " + bad)
          .isEqualTo(400);
    }
    for (String bad : List.of("1e131072", "1e-16384", "1e200000")) {
      assertThat(create(feature(square, "{'name':'P','declaredAreaM2':" + bad + "}")).status())
          .as(bad)
          .isEqualTo(400);
    }
    assertThat(rows()).isEmpty();
    // The largest and smallest storable declared areas are kept. Not checked by the contract
    // validator, which reads JSON numbers as doubles (1e131071 would be infinite there).
    Reply large =
        call(
            "POST",
            null,
            parcels() + LAMBERT,
            feature(square, "{'name':'P','declaredAreaM2':1e131071}"),
            JSON);
    assertThat(large.status()).isEqualTo(201);
    Reply small =
        call(
            "POST",
            null,
            parcels() + LAMBERT,
            feature(rect(200, 0, 300, 100), "{'name':'Q','declaredAreaM2':1e-16383}"),
            JSON);
    assertThat(small.status()).isEqualTo(201);
    assertThat(
            sql.queryForObject(
                "SELECT declared_area_m2 = 1e-16383 FROM parcel WHERE id = ?::uuid",
                Boolean.class,
                small.body().get("id").stringValue()))
        .isTrue();
  }

  @Test
  void shapeIsA400AndGeometryIsA422WithTheFixtureCode() throws Exception {
    String square = rect(0, 0, 100, 100);
    String props = "{'name':'P'}";
    Map<String, String> badRequests =
        Map.of(
            "not JSON", "{'type':'Feature',",
            "wrong geometry type",
                "{'type':'Feature','geometry':{'type':'MultiPolygon','coordinates':[]},'properties':{'name':'P'}}",
            "three numbers",
                feature("[[[650000,670000,1],[650100,670000],[650000,670100]]]", props),
            "string coordinate",
                feature("[[['650000',670000],[650100,670000],[650000,670100]]]", props),
            "null coordinate", feature("[[[null,670000],[650100,670000],[650000,670100]]]", props),
            "NaN token", feature("[[[NaN,670000],[650100,670000],[650000,670100]]]", props),
            "Infinity token",
                feature("[[[Infinity,670000],[650100,670000],[650000,670100]]]", props),
            "unknown property", feature(square, "{'name':'P','colour':'red'}"),
            "empty name", feature(square, "{'name':''}"));
    for (Map.Entry<String, String> c : badRequests.entrySet()) {
      assertThat(create(c.getValue()).status()).as(c.getKey()).isEqualTo(400);
    }

    StringBuilder tooMany = new StringBuilder("[[");
    for (int i = 0; i <= 1001; i++) {
      double a = 2 * Math.PI * (i % 1001) / 1001;
      tooMany
          .append(i == 0 ? "" : ",")
          .append('[')
          .append(m(Math.round(Math.cos(a) * 1_000_000) / 1000.0, 650000))
          .append(',')
          .append(m(Math.round(Math.sin(a) * 1_000_000) / 1000.0, 670000))
          .append(']');
    }
    tooMany.append("]]");
    Map<String, String> geometry =
        Map.of(
            ring(0, 0, 100, 0, 0, 0),
            "geojson-invalid",
            "[[[1e400,670000],[650100,670000],[650100,670100],[1e400,670000]]]",
            "geojson-invalid",
            "[]",
            "geojson-invalid",
            ring(0, 0, 100, 0, 100, 100, 0, 100),
            "not-closed",
            "["
                + rect(0, 0, 100, 100).substring(1, rect(0, 0, 100, 100).length() - 1)
                + ","
                + rect(10, 10, 20, 20).substring(1, rect(10, 10, 20, 20).length() - 1)
                + "]",
            "holes-not-supported",
            tooMany.toString(),
            "too-many-positions",
            rect(0, 0, 100.0001, 100),
            "non-integer-coordinate",
            "[[[0,0],[1,0],[1,1],[0,1],[0,0]]]",
            "out-of-extent");
    for (Map.Entry<String, String> c : geometry.entrySet()) {
      Reply r = create(named(c.getKey(), "G"));
      assertThat(r.status()).as(c.getValue()).isEqualTo(422);
      assertThat(r.code()).isEqualTo(c.getValue());
    }
    // WGS84 outside the extent, and unprojectable.
    for (String outside :
        List.of(
            "[[[2.35,48.85],[2.351,48.85],[2.351,48.851],[2.35,48.851],[2.35,48.85]]]",
            "[[[4.37,91],[4.371,91],[4.371,91.001],[4.37,91.001],[4.37,91]]]")) {
      Reply r = call("POST", PARCELS, parcels(), named(outside, "W"), JSON);
      assertThat(r.status()).isEqualTo(422);
      assertThat(r.code()).isEqualTo("out-of-extent");
    }
    assertThat(rows()).isEmpty();

    // Trailing zeros are not extra decimals; exponent notation is a number like any other.
    Reply zeros =
        create(
            named(
                "[[[650000.1000,670000],[650100,670000],[650100,670100],[650000.1000,670100],"
                    + "[650000.1000,670000]]]",
                "Z"));
    assertThat(zeros.status()).isEqualTo(201);
    Reply exponent =
        create(
            named(
                "[[[6.502E5,670000],[650300,670000],[650300,6.701E5],[6.502E5,6.701E5],"
                    + "[6.502E5,670000]]]",
                "E"));
    assertThat(exponent.status()).isEqualTo(201);
    assertThat(
            sql.queryForList(
                "SELECT ST_AsText(geom) FROM parcel WHERE id IN (?::uuid, ?::uuid) ORDER BY name",
                String.class,
                zeros.body().get("id").stringValue(),
                exponent.body().get("id").stringValue()))
        .containsExactly(
            "POLYGON((650200 670000,650300 670000,650300 670100,650200 670100,650200 670000))",
            "POLYGON((650000.1 670000,650100 670000,650100 670100,650000.1 670100,650000.1 670000))");
    // Unknown members outside properties are ignored (id, bbox, foreign members).
    assertThat(
            create(
                    "{'type':'Feature','id':'x','bbox':[0,0,1,1],'geometry':{'type':'Polygon',"
                        + "'coordinates':"
                        + rect(400, 0, 500, 100)
                        + ",'bbox':[]},'properties':{'name':'F'},'foreign':true}")
                .status())
        .isEqualTo(201);
  }

  // ---- WGS84 round trip down to the stored bytes ----

  @Test
  void aWgs84RenameLeavesEveryStoredByteInPlace() throws Exception {
    // A slanted shared edge and a split vertex on it: the hardest vertices to round-trip.
    String a = createId(ring(0, 0, 100, 0, 130, 100, 0, 100, 0, 0), "A");
    createId(ring(100, 0, 200, 0, 200, 100, 130, 100, 100, 0), "B");
    Reply split =
        call(
            "POST",
            SPLIT,
            parcel(a) + "/split" + LAMBERT,
            plan(-10, 33.333, 210, 33.333),
            JSON,
            "If-Match",
            "\"1\"");
    assertThat(split.status()).isEqualTo(201);
    assertThat(split.body().get("updatedNeighbours")).hasSize(1);
    List<String> before = rows();

    for (JsonNode feature : call("GET", PARCELS, parcels(), null, null).body().get("features")) {
      String id = feature.get("id").stringValue();
      String renamed =
          "{\"type\":\"Feature\",\"geometry\":"
              + feature.get("geometry")
              + ",\"properties\":{\"name\":\"renamed\"}}";
      Reply r = call("GET", PARCEL, parcel(id), null, null);
      Reply saved =
          call(
              "PUT",
              PARCEL,
              parcel(id),
              renamed.replace('"', '\''),
              "application/geo+json",
              "If-Match",
              r.header("ETag"));
      assertThat(saved.status()).as(saved.raw().body()).isEqualTo(200);
    }
    List<String> after = rows();
    assertThat(after).hasSameSizeAs(before);
    for (int i = 0; i < before.size(); i++) {
      String[] was = before.get(i).split(" ", -1);
      String[] now = after.get(i).split(" ", -1);
      assertThat(now[0]).isEqualTo(was[0]);
      assertThat(now[3]).as("geometry bytes of " + was[0]).isEqualTo(was[3]);
    }
  }

  // ---- split ----

  @Test
  void aCutThroughAVertexOnANeighbourEdgeUpdatesTheNeighbour() throws Exception {
    String a = createId(rect(0, 0, 100, 100), "A");
    String b = createId(rect(100, -50, 200, 150), "B");
    Reply split =
        call(
            "POST",
            SPLIT,
            parcel(a) + "/split" + LAMBERT,
            plan(-10, -10, 110, 110),
            JSON,
            "If-Match",
            "\"1\"");
    assertThat(split.status()).as(split.raw().body()).isEqualTo(201);
    JsonNode neighbours = split.body().get("updatedNeighbours");
    assertThat(neighbours).hasSize(1);
    assertThat(neighbours.get(0).get("id").stringValue()).isEqualTo(b);
    assertThat(neighbours.get(0).get("properties").get("version").longValue()).isEqualTo(2);
    assertThat(version(b)).isEqualTo(2);
    assertThat(neighbours.get(0).get("geometry").get("coordinates").get(0).toString())
        .contains("[650100,670100]");
    assertThat(overlappingActivePairs()).isZero();
  }

  @Test
  void aSplitWhoseSnappedVertexWouldEnterAThirdParcelChangesNothing() throws Exception {
    // Parent edge (0,0)-(3,7) m; the cut at y = 0.351 m meets it at x = 0.150428... m, snapped
    // to 0.150 m, 0.43 mm outside the parent and inside C, which touches the parent only at
    // (0.150, 0.350). B shares the parent's right edge, where the cut adds a vertex.
    String a = createId(ring(0, 0, 10, 0, 10, 7, 3, 7, 0, 0), "A");
    String b = createId(ring(10, 0, 20, 0, 20, 7, 10, 7, 10, 0), "B");
    String c = createId(ring(0.15, 0.35, 0.35, 1.35, -5, 1.35, 0.15, 0.35), "C");
    List<String> before = rows();
    assertThat(before).hasSize(3);

    Reply refused =
        call(
            "POST",
            SPLIT,
            parcel(a) + "/split" + LAMBERT,
            plan(-1, 0.351, 11, 0.351),
            JSON,
            "If-Match",
            "\"1\"");
    assertThat(refused.status()).isEqualTo(422);
    assertThat(refused.body().get("type").stringValue())
        .isIn("urn:parcel-service:problem:invalid-split", "urn:parcel-service:problem:overlap");
    assertThat(rows())
        .as("parent, neighbour and third parcel unchanged; no pieces")
        .isEqualTo(before);
    assertThat(List.of(version(a), version(b), version(c))).containsExactly(1L, 1L, 1L);
    assertThat(overlappingActivePairs()).isZero();
  }

  /**
   * A split of A (adds a vertex to B) races a rename of B holding B's version 1. Whatever order the
   * dataset lock gives them, the split succeeds; the rename either goes first (B ends at version 3
   * with the vertex) or is stale (412, B at version 2 with the vertex). B never loses the split's
   * vertex and no active pair overlaps.
   */
  @Test
  void aSplitRacingANeighbourReplaceNeverLosesTheSharedVertex() throws Exception {
    int renamedFirst = 0;
    int stale = 0;
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int iteration = 0; iteration < 10; iteration++) {
        dataset = newDataset();
        String a = createId(rect(0, 0, 100, 100), "A");
        String b = createId(rect(100, 0, 200, 100), "B");
        CyclicBarrier start = new CyclicBarrier(2);
        Future<Reply> split =
            pool.submit(() -> {
              start.await(10, TimeUnit.SECONDS);
              return call(
                  "POST",
                  SPLIT,
                  parcel(a) + "/split" + LAMBERT,
                  plan(-10, 50, 110, 50),
                  JSON,
                  "If-Match",
                  "\"1\"");
            });
        Future<Reply> rename =
            pool.submit(() -> {
              start.await(10, TimeUnit.SECONDS);
              return call(
                  "PUT",
                  PARCEL,
                  parcel(b) + LAMBERT,
                  named(rect(100, 0, 200, 100), "B renamed"),
                  JSON,
                  "If-Match",
                  "\"1\"");
            });
        Reply s = split.get(30, TimeUnit.SECONDS);
        Reply r = rename.get(30, TimeUnit.SECONDS);
        assertThat(s.status()).as("iteration " + iteration).isEqualTo(201);
        assertThat(r.status()).as("iteration " + iteration).isIn(200, 412);
        Reply bNow = call("GET", PARCEL, parcel(b) + LAMBERT, null, null);
        assertThat(bNow.body().get("geometry").get("coordinates").get(0).toString())
            .as("iteration " + iteration)
            .contains("[650100,670050]");
        if (r.status() == 200) {
          renamedFirst++;
          assertThat(version(b)).isEqualTo(3);
        } else {
          stale++;
          assertThat(r.body().get("currentVersion").longValue()).isEqualTo(2);
          assertThat(version(b)).isEqualTo(2);
        }
        assertThat(overlappingActivePairs()).isZero();
      }
    } finally {
      pool.shutdownNow();
    }
    System.out.println("split vs rename: rename first " + renamedFirst + ", stale " + stale);
  }

  // ---- overlap conflicts ----

  @Test
  void overlapConflictsArePolygonalCanonicalAndInTheRequestCrs() throws Exception {
    String e = createId(rect(0, 0, 100, 100), "E");
    String g = createId(rect(100, 0, 200, 95), "G");
    createId(rect(-100, 100, 0, 300), "F"); // shares N's left edge only
    // N overlaps E in (80..100, 90..100) and also runs along E's top edge (0..50, 100): the
    // intersection is a polygon plus a line. N overlaps G in (100..120, 90..95).
    String n = ring(0, 100, 50, 100, 50, 110, 80, 110, 80, 90, 120, 90, 120, 200, 0, 200, 0, 100);
    Reply overlap = create(named(n, "N"));
    assertThat(overlap.status()).isEqualTo(422);
    JsonNode conflicts = overlap.body().get("conflicts");
    assertThat(conflicts).hasSize(2);
    for (JsonNode conflict : conflicts) {
      String id = conflict.get("parcelId").stringValue();
      assertThat(id).isIn(e, g);
      double expected = id.equals(e) ? 200 : 100;
      assertThat(conflict.get("overlapAreaM2").doubleValue()).isCloseTo(expected, within(1e-6));
      List<List<Double>> shell = shell(conflict.get("overlap"));
      assertThat(shell)
          .isEqualTo(
              id.equals(e)
                  ? List.of(
                      List.of(650080.0, 670090.0),
                      List.of(650100.0, 670090.0),
                      List.of(650100.0, 670100.0),
                      List.of(650080.0, 670100.0),
                      List.of(650080.0, 670090.0))
                  : List.of(
                      List.of(650100.0, 670090.0),
                      List.of(650120.0, 670090.0),
                      List.of(650120.0, 670095.0),
                      List.of(650100.0, 670095.0),
                      List.of(650100.0, 670090.0)));
    }

    // The same check in WGS84: E sent back as read is an equal shape, a full overlap.
    JsonNode eWgs84 = call("GET", PARCEL, parcel(e), null, null).body().get("geometry");
    Reply equal =
        call(
            "POST",
            PARCELS,
            parcels(),
            "{\"type\":\"Feature\",\"geometry\":" + eWgs84 + ",\"properties\":{\"name\":\"E2\"}}",
            JSON);
    assertThat(equal.status()).isEqualTo(422);
    JsonNode only = equal.body().get("conflicts");
    assertThat(only).hasSize(1);
    assertThat(only.get(0).get("parcelId").stringValue()).isEqualTo(e);
    assertThat(only.get(0).get("overlapAreaM2").doubleValue()).isCloseTo(10000, within(1e-6));
    List<List<Double>> shell = shell(only.get(0).get("overlap"));
    assertThat(shell).isEqualTo(shell(eWgs84));
  }

  /**
   * The shell of a Polygon or one-part MultiPolygon, checked to be closed, counter-clockwise and
   * starting at its smallest vertex.
   */
  private static List<List<Double>> shell(JsonNode geometry) {
    JsonNode rings =
        geometry.get("type").stringValue().equals("MultiPolygon")
            ? geometry.get("coordinates").get(0)
            : geometry.get("coordinates");
    assertThat(geometry.get("type").stringValue()).isIn("Polygon", "MultiPolygon");
    if (geometry.get("type").stringValue().equals("MultiPolygon")) {
      assertThat(geometry.get("coordinates")).hasSize(1);
    }
    List<List<Double>> out = new ArrayList<>();
    for (JsonNode p : rings.get(0)) {
      out.add(List.of(p.get(0).doubleValue(), p.get(1).doubleValue()));
    }
    assertThat(out.get(0)).isEqualTo(out.get(out.size() - 1));
    double twiceArea = 0;
    for (int i = 0; i + 1 < out.size(); i++) {
      twiceArea +=
          out.get(i).get(0) * out.get(i + 1).get(1) - out.get(i + 1).get(0) * out.get(i).get(1);
    }
    assertThat(twiceArea).as("counter-clockwise " + out).isPositive();
    for (List<Double> p : out) {
      assertThat(
              p.get(0) > out.get(0).get(0)
                  || (p.get(0).equals(out.get(0).get(0)) && p.get(1) >= out.get(0).get(1)))
          .as("starts at the smallest vertex " + out)
          .isTrue();
    }
    return out;
  }

  // ---- CORS ----

  @Test
  void corsPreflightForASplitAndNoAllowOriginForOthers() throws Exception {
    String id = createId(rect(0, 0, 100, 100), "P");
    Reply preflight =
        call(
            "OPTIONS",
            null,
            parcel(id) + "/split",
            null,
            null,
            "Origin",
            "http://localhost:5173",
            "Access-Control-Request-Method",
            "POST",
            "Access-Control-Request-Headers",
            "If-Match, Content-Type");
    assertThat(preflight.status()).isEqualTo(200);
    assertThat(preflight.header("Access-Control-Allow-Origin")).isEqualTo("http://localhost:5173");
    Reply created =
        call(
            "POST",
            PARCELS,
            parcels() + LAMBERT,
            named(rect(200, 0, 300, 100), "Q"),
            JSON,
            "Origin",
            "http://editor.example.test");
    assertThat(created.status()).isEqualTo(201);
    assertThat(created.header("Access-Control-Allow-Origin"))
        .isEqualTo("http://editor.example.test");
    assertThat(created.header("Access-Control-Expose-Headers"))
        .contains("ETag")
        .contains("Location")
        .contains("Content-Crs");
    // Another origin: the browser gets no Access-Control-Allow-Origin, so it cannot read the reply.
    HttpResponse<String> other =
        http.send(
            HttpRequest.newBuilder(URI.create("http://localhost:" + port + parcel(id)))
                .header("Origin", "http://elsewhere.example.test")
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(other.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
  }
}
