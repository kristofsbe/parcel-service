package be.kristofs.parcels.app.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The REST API end to end (real HTTP, real PostGIS), every response checked against {@code
 * contracts/openapi.yaml} by {@link ContractValidator}. The last test requires that every status
 * the contract declares for every operation was produced at least once, plus both 422 problem types
 * of create and split and the three 409 types.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties =
        "parcel-service.cors.allowed-origins=http://localhost:5173,http://editor.example.test")
@Import(ApiTestConfig.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ApiContractIT {

  private static final String DATASETS = "/datasets";
  private static final String DATASET = "/datasets/{datasetId}";
  private static final String PARCELS = "/datasets/{datasetId}/parcels";
  private static final String PARCEL = "/datasets/{datasetId}/parcels/{parcelId}";
  private static final String SPLIT = "/datasets/{datasetId}/parcels/{parcelId}/split";
  private static final String LAMBERT = "?crs=EPSG:3812";
  private static final String UNKNOWN = "/0f6c1a2e-1111-4222-8333-944455556666";
  private static final String GEO = "application/geo+json";
  private static final String JSON = "application/json";
  private static final String PROBLEM = "application/problem+json";
  private static final Set<String> PROBLEM_TYPES =
      Stream.of(
              "bad-request",
              "not-found",
              "retired",
              "has-children",
              "has-parent",
              "stale",
              "precondition-required",
              "invalid-geometry",
              "overlap",
              "invalid-split")
          .map(slug -> "urn:parcel-service:problem:" + slug)
          .collect(Collectors.toUnmodifiableSet());

  @Value("${local.server.port}")
  int port;

  @Autowired ApiTestConfig.ConflictInjector conflicts;

  private final HttpClient http = HttpClient.newHttpClient();
  private final JsonMapper json = JsonMapper.shared();
  private final List<String> violations = new ArrayList<>();
  private final Set<String> problemTypes = new TreeSet<>();
  private ContractValidator contract;

  // Shared state between the ordered tests.
  private String dataset = "";
  private String a = "";
  private String b = "";

  @BeforeAll
  void loadContract() throws IOException {
    contract = new ContractValidator(Path.of("../contracts/openapi.yaml"));
  }

  // ---- helpers ----

  record Reply(int status, HttpResponse<String> raw, JsonNode body) {
    String header(String name) {
      return raw.headers().firstValue(name).orElse("");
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
    if (template != null) {
      for (String v : contract.violations(method, template, response)) {
        violations.add(method + " " + path + " -> " + response.statusCode() + ": " + v);
      }
    }
    JsonNode parsed;
    try {
      parsed = response.body().isEmpty() ? json.missingNode() : json.readTree(response.body());
    } catch (JacksonException notJson) {
      parsed = json.missingNode(); // HTML page, plain-text CORS refusal
    }
    if (response.headers().firstValue("Content-Type").orElse("").startsWith(PROBLEM)) {
      for (String v : problemViolations(response.statusCode(), parsed)) {
        violations.add(method + " " + path + " -> " + response.statusCode() + ": " + v);
      }
    }
    if (parsed.has("type") && parsed.path("type").stringValue("").startsWith("urn:")) {
      problemTypes.add(
          template + " " + response.statusCode() + " " + parsed.get("type").stringValue());
    }
    return new Reply(response.statusCode(), response, parsed);
  }

  /**
   * Every problem body: one of the contract's problem types, {@code status} equal to the HTTP
   * status, and a {@code detail} without stack traces or SQL.
   */
  static List<String> problemViolations(int status, JsonNode body) {
    List<String> out = new ArrayList<>();
    if (!PROBLEM_TYPES.contains(body.path("type").stringValue(""))) {
      out.add("problem type '" + body.path("type") + "' is not one of the contract's");
    }
    if (body.path("status").intValue(-1) != status) {
      out.add("problem status " + body.path("status") + " differs from HTTP status " + status);
    }
    String detail = body.path("detail").stringValue("");
    for (String leak :
        List.of("Exception", "\tat ", "SQL", "ERROR:", "org.hibernate", "jdbc", "be.kristofs")) {
      if (detail.contains(leak)) {
        out.add("problem detail leaks '" + leak + "': " + detail);
      }
    }
    return out;
  }

  private Reply get(@Nullable String template, String path)
      throws IOException, InterruptedException {
    return call("GET", template, path, null, null);
  }

  /** A closed ring in EPSG:3812 metres, offsets from (650000, 670000), as given. */
  private static String ring(double... xy) {
    StringBuilder s = new StringBuilder("[[");
    for (int i = 0; i < xy.length; i += 2) {
      s.append(i == 0 ? "" : ",")
          .append('[')
          .append(BigDecimal.valueOf(650000 + xy[i]).stripTrailingZeros().toPlainString())
          .append(',')
          .append(BigDecimal.valueOf(670000 + xy[i + 1]).stripTrailingZeros().toPlainString())
          .append(']');
    }
    return s.append("]]").toString();
  }

  private static String rect(double x1, double y1, double x2, double y2) {
    return ring(x1, y1, x2, y1, x2, y2, x1, y2, x1, y1);
  }

  private static String feature(String coordinates, String name) {
    return "{'type':'Feature','geometry':{'type':'Polygon','coordinates':"
        + coordinates
        + "},'properties':{'name':'"
        + name
        + "'}}";
  }

  private static String plan(String... lines) {
    List<String> out = new ArrayList<>();
    for (String l : lines) {
      out.add("{'type':'LineString','coordinates':" + l + "}");
    }
    return "{'lines':[" + String.join(",", out) + "]}";
  }

  private static String line(double x1, double y1, double x2, double y2) {
    return "[["
        + (650000 + x1)
        + ","
        + (670000 + y1)
        + "],["
        + (650000 + x2)
        + ","
        + (670000 + y2)
        + "]]";
  }

  /** A cut polyline: the outer brackets of {@link #ring} without its ring wrapper. */
  private static String polyline(double... xy) {
    String r = ring(xy);
    return r.substring(1, r.length() - 1);
  }

  private Reply create(String coordinates, String name) throws IOException, InterruptedException {
    return call(
        "POST",
        PARCELS,
        "/datasets/" + dataset + "/parcels" + LAMBERT,
        feature(coordinates, name),
        GEO);
  }

  private String parcelPath(String id) {
    return "/datasets/" + dataset + "/parcels/" + id;
  }

  private static List<List<Double>> ringOf(Reply r) {
    List<List<Double>> out = new ArrayList<>();
    for (JsonNode p : r.body().path("geometry").path("coordinates").get(0)) {
      out.add(List.of(p.get(0).doubleValue() - 650000, p.get(1).doubleValue() - 670000));
    }
    return out;
  }

  private static List<List<Double>> pts(double... xy) {
    List<List<Double>> out = new ArrayList<>();
    for (int i = 0; i < xy.length; i += 2) {
      out.add(List.of(xy[i], xy[i + 1]));
    }
    return out;
  }

  // ---- rules and datasets ----

  @Test
  @Order(1)
  void rulesAndDatasets() throws Exception {
    Reply rules = get("/rules", "/rules");
    assertThat(rules.status()).isEqualTo(200);
    assertThat(rules.body().get("fixturesVersion").stringValue()).isEqualTo("0.2.0");
    assertThat(rules.body().path("extent").path("minX").decimalValue())
        .isEqualByComparingTo("500000");
    assertThat(rules.body().get("maxVertices").intValue()).isEqualTo(1000);

    Reply created = call("POST", DATASETS, DATASETS, "{'name':'Demo'}", JSON);
    assertThat(created.status()).isEqualTo(201);
    dataset = created.body().get("id").stringValue();
    assertThat(created.header("Location")).isEqualTo("/datasets/" + dataset);

    Reply read = get(DATASET, "/datasets/" + dataset);
    assertThat(read.status()).isEqualTo(200);
    assertThat(read.body().get("name").stringValue()).isEqualTo("Demo");
    assertThat(read.body().get("createdAt").stringValue())
        .isEqualTo(created.body().get("createdAt").stringValue());

    assertThat(call("POST", DATASETS, DATASETS, "{'name':''}", JSON).status()).isEqualTo(400);
    assertThat(call("POST", DATASETS, DATASETS, "{'name':'x','extra':1}", JSON).status())
        .isEqualTo(400);
    assertThat(call("POST", DATASETS, DATASETS, "not json", JSON).status()).isEqualTo(400);
    assertThat(get(DATASET, "/datasets" + UNKNOWN).status()).isEqualTo(404);
    assertThat(get(DATASET, "/datasets/not-a-uuid").status()).isEqualTo(404);
  }

  // ---- create, read, list ----

  @Test
  @Order(2)
  void createReadAndList() throws Exception {
    // Clockwise, starting top right: stored and returned in canonical form.
    Reply created = create(ring(100, 100, 100, 0, 0, 0, 0, 100, 100, 100), "A");
    assertThat(created.status()).isEqualTo(201);
    a = created.body().get("id").stringValue();
    assertThat(created.header("ETag")).isEqualTo("\"1\"");
    assertThat(created.header("Location")).isEqualTo(parcelPath(a));
    assertThat(created.header("Content-Crs"))
        .isEqualTo("<http://www.opengis.net/def/crs/EPSG/0/3812>");
    assertThat(ringOf(created)).isEqualTo(pts(0, 0, 100, 0, 100, 100, 0, 100, 0, 0));
    JsonNode props = created.body().get("properties");
    assertThat(props.get("areaM2").decimalValue()).isEqualByComparingTo("10000");
    assertThat(props.get("version").longValue()).isEqualTo(1);
    assertThat(props.get("status").stringValue()).isEqualTo("active");
    assertThat(props.get("datasetId").stringValue()).isEqualTo(dataset);

    // Shared edge: allowed.
    Reply shared = create(rect(100, 0, 200, 100), "B");
    assertThat(shared.status()).isEqualTo(201);
    b = shared.body().get("id").stringValue();

    // Overlap: 422 with the conflict in the request CRS.
    Reply overlap = create(rect(50, 50, 150, 150), "X");
    assertThat(overlap.status()).isEqualTo(422);
    assertThat(overlap.body().get("type").stringValue())
        .isEqualTo("urn:parcel-service:problem:overlap");
    assertThat(overlap.body().get("conflicts")).hasSize(2);
    assertThat(overlap.body().get("conflicts").get(0).get("overlapAreaM2").doubleValue())
        .isEqualTo(2500.0);
    // Containment and equality count as overlap.
    assertThat(create(rect(10, 10, 20, 20), "inside").status()).isEqualTo(422);
    assertThat(create(rect(0, 0, 100, 100), "equal").status()).isEqualTo(422);

    // Geometry rules: 422 with one reason code.
    Reply offGrid = create(rect(300, 0, 400.0001, 100), "off grid");
    assertThat(offGrid.status()).isEqualTo(422);
    assertThat(offGrid.body().get("type").stringValue())
        .isEqualTo("urn:parcel-service:problem:invalid-geometry");
    assertThat(offGrid.body().get("reasons").get(0).get("code").stringValue())
        .isEqualTo("non-integer-coordinate");
    Reply notClosed = create(ring(300, 0, 400, 0, 400, 100, 300, 100), "open");
    assertThat(notClosed.body().get("reasons").get(0).get("code").stringValue())
        .isEqualTo("not-closed");
    Reply tooSmall = create(rect(300, 0, 300.5, 0.5), "small");
    assertThat(tooSmall.body().get("reasons").get(0).get("code").stringValue())
        .isEqualTo("below-minimum-area");

    // JSON shape: 400; unknown dataset: 404.
    assertThat(
            call("POST", PARCELS, "/datasets/" + dataset + "/parcels", "{'type':'Feature'}", GEO)
                .status())
        .isEqualTo(400);
    assertThat(
            call(
                    "POST",
                    PARCELS,
                    "/datasets" + UNKNOWN + "/parcels" + LAMBERT,
                    feature(rect(300, 0, 400, 100), "C"),
                    JSON)
                .status())
        .isEqualTo(404);

    // WGS84 (the default): rounded to the grid, returned with 9 decimals.
    Reply wgs84 =
        call(
            "POST",
            PARCELS,
            "/datasets/" + dataset + "/parcels",
            feature(
                "[[[4.3730,50.8404],[4.3740,50.8404],[4.3740,50.8410],[4.3730,50.8410],[4.3730,50.8404]]]",
                "W"),
            JSON);
    assertThat(wgs84.status()).isEqualTo(201);
    assertThat(wgs84.header("Content-Crs"))
        .isEqualTo("<http://www.opengis.net/def/crs/OGC/1.3/CRS84>");
    String w = wgs84.body().get("id").stringValue();
    Reply wInLambert = get(PARCEL, parcelPath(w) + LAMBERT);
    for (JsonNode p : wInLambert.body().path("geometry").path("coordinates").get(0)) {
      assertThat(p.get(0).decimalValue().scale()).isLessThanOrEqualTo(3);
    }

    Reply read = get(PARCEL, parcelPath(a) + LAMBERT);
    assertThat(read.status()).isEqualTo(200);
    assertThat(read.header("ETag")).isEqualTo("\"1\"");
    assertThat(ringOf(read)).isEqualTo(ringOf(created));
    assertThat(read.body().get("properties").get("createdAt").stringValue())
        .isEqualTo(props.get("createdAt").stringValue());
    assertThat(get(PARCEL, "/datasets/" + dataset + "/parcels" + UNKNOWN).status()).isEqualTo(404);

    Reply list = get(PARCELS, "/datasets/" + dataset + "/parcels" + LAMBERT);
    assertThat(list.status()).isEqualTo(200);
    assertThat(list.header("Content-Type")).startsWith(GEO);
    List<String> ids = new ArrayList<>();
    list.body().get("features").forEach(f -> ids.add(f.get("id").stringValue()));
    assertThat(ids).containsExactlyInAnyOrder(a, b, w).isSorted();
    assertThat(get(PARCELS, "/datasets" + UNKNOWN + "/parcels").status()).isEqualTo(404);
  }

  // ---- replace ----

  @Test
  @Order(3)
  void replace() throws Exception {
    String path = parcelPath(a) + LAMBERT;
    String body = feature(rect(0, 0, 100, 100), "A renamed");
    Reply ok = call("PUT", PARCEL, path, body, GEO, "If-Match", "\"1\"");
    assertThat(ok.status()).isEqualTo(200);
    assertThat(ok.header("ETag")).isEqualTo("\"2\"");
    assertThat(ok.body().get("properties").get("name").stringValue()).isEqualTo("A renamed");

    Reply stale = call("PUT", PARCEL, path, body, GEO, "If-Match", "\"1\"");
    assertThat(stale.status()).isEqualTo(412);
    assertThat(stale.body().get("currentVersion").longValue()).isEqualTo(2);
    assertThat(call("PUT", PARCEL, path, body, GEO).status()).isEqualTo(428);
    for (String bad : List.of("*", "W/\"2\"", "\"1\", \"2\"", "2")) {
      assertThat(call("PUT", PARCEL, path, body, GEO, "If-Match", bad).status())
          .as(bad)
          .isEqualTo(400);
    }
    assertThat(call("PUT", PARCEL, path, "{'type':'Feature'}", GEO, "If-Match", "\"2\"").status())
        .isEqualTo(400);
    assertThat(
            call(
                    "PUT",
                    PARCEL,
                    "/datasets/" + dataset + "/parcels" + UNKNOWN + LAMBERT,
                    body,
                    GEO,
                    "If-Match",
                    "\"2\"")
                .status())
        .isEqualTo(404);
    Reply invalid =
        call(
            "PUT",
            PARCEL,
            path,
            feature(ring(0, 0, 100, 100, 100, 0, 0, 100, 0, 0), "bow"),
            GEO,
            "If-Match",
            "\"2\"");
    assertThat(invalid.status()).isEqualTo(422);
    assertThat(invalid.body().get("reasons").get(0).get("code").stringValue())
        .isEqualTo("self-intersection");
    Reply overlap =
        call("PUT", PARCEL, path, feature(rect(0, 0, 150, 100), "A"), GEO, "If-Match", "\"2\"");
    assertThat(overlap.status()).isEqualTo(422);
    assertThat(overlap.body().get("conflicts").get(0).get("parcelId").stringValue()).isEqualTo(b);
  }

  // ---- split ----

  @Test
  @Order(4)
  void split() throws Exception {
    String path = parcelPath(a) + "/split" + LAMBERT;
    String cut = plan(line(-10, 50, 110, 50));

    assertThat(call("POST", SPLIT, path, cut, JSON).status()).isEqualTo(428);
    assertThat(call("POST", SPLIT, path, cut, JSON, "If-Match", "W/\"2\"").status()).isEqualTo(400);
    assertThat(call("POST", SPLIT, path, "{'lines':[],'x':1}", JSON, "If-Match", "\"2\"").status())
        .isEqualTo(400);
    Reply stale = call("POST", SPLIT, path, cut, JSON, "If-Match", "\"1\"");
    assertThat(stale.status()).isEqualTo(412);
    assertThat(stale.body().get("currentVersion").longValue()).isEqualTo(2);
    assertThat(
            call(
                    "POST",
                    SPLIT,
                    "/datasets/" + dataset + "/parcels" + UNKNOWN + "/split",
                    cut,
                    JSON,
                    "If-Match",
                    "\"1\"")
                .status())
        .isEqualTo(404);

    Reply empty = call("POST", SPLIT, path, "{'lines':[]}", JSON, "If-Match", "\"2\"");
    assertThat(empty.status()).isEqualTo(422);
    assertThat(empty.body().get("reasons").get(0).get("code").stringValue())
        .isEqualTo("plan-empty");
    Reply misses =
        call("POST", SPLIT, path, plan(line(300, -10, 300, 110)), JSON, "If-Match", "\"2\"");
    assertThat(misses.status()).isEqualTo(422);
    JsonNode reason = misses.body().get("reasons").get(0);
    assertThat(reason.get("code").stringValue()).isEqualTo("plan-line-invalid");
    assertThat(reason.get("lineIndex").intValue()).isZero();
    assertThat(reason.get("lineReason").stringValue()).isEqualTo("cut-misses-parcel");
    Reply offGrid =
        call(
            "POST",
            SPLIT,
            path,
            plan("[[649990.0001,670050],[650110,670050]]"),
            JSON,
            "If-Match",
            "\"2\"");
    assertThat(offGrid.body().get("reasons").get(0).get("lineReason").stringValue())
        .isEqualTo("non-integer-coordinate");

    // The final database check refuses: everything written before it rolls back.
    conflicts.armOnce(UUID.fromString(b));
    Reply refused = call("POST", SPLIT, path, cut, JSON, "If-Match", "\"2\"");
    assertThat(refused.status()).isEqualTo(422);
    assertThat(refused.body().get("type").stringValue())
        .isEqualTo("urn:parcel-service:problem:overlap");
    Reply unchanged = get(PARCEL, parcelPath(a) + LAMBERT);
    assertThat(unchanged.header("ETag")).isEqualTo("\"2\"");
    assertThat(unchanged.body().get("properties").get("status").stringValue()).isEqualTo("active");
    assertThat(get(PARCEL, parcelPath(b) + LAMBERT).header("ETag")).isEqualTo("\"1\"");
    assertThat(get(PARCELS, "/datasets/" + dataset + "/parcels?status=all").body().get("features"))
        .hasSize(3);

    // The split itself.
    Reply split = call("POST", SPLIT, path, cut, JSON, "If-Match", "\"2\"");
    assertThat(split.status()).isEqualTo(201);
    assertThat(split.header("Content-Crs"))
        .isEqualTo("<http://www.opengis.net/def/crs/EPSG/0/3812>");
    JsonNode parent = split.body().get("parent");
    assertThat(parent.get("properties").get("status").stringValue()).isEqualTo("retired");
    assertThat(parent.get("properties").get("version").longValue()).isEqualTo(3);
    JsonNode pieces = split.body().get("pieces");
    assertThat(pieces).hasSize(2);
    assertThat(pieces.get(0).get("properties").get("name").stringValue()).isEqualTo("A renamed 1");
    assertThat(pieces.get(1).get("properties").get("name").stringValue()).isEqualTo("A renamed 2");
    List<String> childIds = new ArrayList<>();
    parent.get("properties").get("childIds").forEach(c -> childIds.add(c.stringValue()));
    assertThat(childIds)
        .containsExactlyInAnyOrder(
            pieces.get(0).get("id").stringValue(), pieces.get(1).get("id").stringValue())
        .isSorted();
    for (JsonNode piece : pieces) {
      assertThat(piece.get("properties").get("parentId").stringValue()).isEqualTo(a);
      assertThat(piece.get("properties").get("version").longValue()).isEqualTo(1);
    }
    JsonNode neighbours = split.body().get("updatedNeighbours");
    assertThat(neighbours).hasSize(1);
    assertThat(neighbours.get(0).get("id").stringValue()).isEqualTo(b);
    assertThat(neighbours.get(0).get("properties").get("version").longValue()).isEqualTo(2);
    Reply bNow = get(PARCEL, parcelPath(b) + LAMBERT);
    assertThat(ringOf(bNow)).isEqualTo(pts(100, 0, 200, 0, 200, 100, 100, 100, 100, 50, 100, 0));

    // A stale split against the now-retired parent returns 412 with currentVersion before 409.
    Reply staleSplit = call("POST", SPLIT, path, cut, JSON, "If-Match", "\"2\"");
    assertThat(staleSplit.status()).isEqualTo(412);
    assertThat(staleSplit.body().get("currentVersion").longValue()).isEqualTo(3);

    // The retired parent: 409 for every change when If-Match matches its current version.
    assertThat(call("POST", SPLIT, path, cut, JSON, "If-Match", "\"3\"").status()).isEqualTo(409);
    assertThat(
            call(
                    "PUT",
                    PARCEL,
                    parcelPath(a) + LAMBERT,
                    feature(rect(0, 0, 100, 100), "A"),
                    GEO,
                    "If-Match",
                    "\"3\"")
                .status())
        .isEqualTo(409);
    Reply retiredRead = get(PARCEL, parcelPath(a));
    assertThat(retiredRead.body().get("properties").get("childIds")).hasSize(2);
    var all = get(PARCELS, "/datasets/" + dataset + "/parcels?status=all").body().get("features");
    assertThat(all).hasSize(5);
    assertThat(all.values())
        .filteredOn(p -> p.get("id").stringValue().equals(a))
        .extracting(p -> p.get("properties").get("childIds"))
        .containsExactly(retiredRead.body().get("properties").get("childIds"));
    assertThat(get(PARCELS, "/datasets/" + dataset + "/parcels").body().get("features")).hasSize(4);

    // Read, rename, save in WGS84 never moves a vertex (shared vertex included).
    Reply bWgs84 = get(PARCEL, parcelPath(b));
    String renamed =
        "{'type':'Feature','geometry':"
            + bWgs84.body().get("geometry").toString().replace('"', '\'')
            + ",'properties':{'name':'B renamed'}}";
    Reply saved =
        call("PUT", PARCEL, parcelPath(b), renamed, GEO, "If-Match", bWgs84.header("ETag"));
    assertThat(saved.status()).isEqualTo(200);
    assertThat(ringOf(get(PARCEL, parcelPath(b) + LAMBERT))).isEqualTo(ringOf(bNow));

    // Deleting lineage: 409 has-children / has-parent.
    Reply hasChildren = call("DELETE", PARCEL, parcelPath(a), null, null, "If-Match", "\"3\"");
    assertThat(hasChildren.status()).isEqualTo(409);
    assertThat(hasChildren.body().get("type").stringValue())
        .isEqualTo("urn:parcel-service:problem:has-children");
    Reply hasParent =
        call(
            "DELETE",
            PARCEL,
            parcelPath(pieces.get(0).get("id").stringValue()),
            null,
            null,
            "If-Match",
            "\"1\"");
    assertThat(hasParent.status()).isEqualTo(409);
    assertThat(hasParent.body().get("type").stringValue())
        .isEqualTo("urn:parcel-service:problem:has-parent");
  }

  // ---- polyline split ----

  @Test
  @Order(8)
  void polylineSplit() throws Exception {
    String p = create(rect(800, 0, 900, 100), "P").body().get("id").stringValue();
    String path = parcelPath(p) + "/split" + LAMBERT;

    Reply crossing =
        call(
            "POST",
            SPLIT,
            path,
            plan(polyline(790, 50, 860, 50, 860, 20, 840, 20, 840, 110)),
            JSON,
            "If-Match",
            "\"1\"");
    assertThat(crossing.status()).isEqualTo(422);
    JsonNode reason = crossing.body().get("reasons").get(0);
    assertThat(reason.get("code").stringValue()).isEqualTo("plan-line-invalid");
    assertThat(reason.get("lineIndex").intValue()).isZero();
    assertThat(reason.get("lineReason").stringValue()).isEqualTo("cut-self-intersects");

    double[] tooMany = new double[2 * 65];
    for (int i = 0; i < 65; i++) {
      tooMany[2 * i] = 790 + i;
      tooMany[2 * i + 1] = 50 + (i % 2);
    }
    // 65 positions and a single position: 422 cut-point-count (contract v0.4.1), not 400.
    for (String bad : List.of(polyline(tooMany), polyline(800, 50))) {
      Reply count = call("POST", SPLIT, path, plan(bad), JSON, "If-Match", "\"1\"");
      assertThat(count.status()).as(bad).isEqualTo(422);
      JsonNode countReason = count.body().get("reasons").get(0);
      assertThat(countReason.get("code").stringValue()).isEqualTo("plan-line-invalid");
      assertThat(countReason.get("lineReason").stringValue()).isEqualTo("cut-point-count");
    }

    // Bend inside at (850, 50); entry (800, 25) and exit (900, 25) on the side edges.
    Reply split =
        call(
            "POST",
            SPLIT,
            path,
            plan(polyline(790, 20, 850, 50, 910, 20)),
            JSON,
            "If-Match",
            "\"1\"");
    assertThat(split.status()).isEqualTo(201);
    JsonNode pieces = split.body().get("pieces");
    assertThat(pieces).hasSize(2);
    List<String> areas = new ArrayList<>();
    for (JsonNode piece : pieces) {
      areas.add(
          piece
              .get("properties")
              .get("areaM2")
              .decimalValue()
              .stripTrailingZeros()
              .toPlainString());
      List<List<Double>> ring = new ArrayList<>();
      for (JsonNode q : piece.get("geometry").get("coordinates").get(0)) {
        ring.add(List.of(q.get(0).doubleValue() - 650000, q.get(1).doubleValue() - 670000));
      }
      assertThat(ring).containsAll(pts(800, 25, 850, 50, 900, 25));
    }
    assertThat(areas).containsExactlyInAnyOrder("3750", "6250");
  }

  // ---- delete ----

  @Test
  @Order(5)
  void delete() throws Exception {
    String c = create(rect(500, 0, 600, 100), "C").body().get("id").stringValue();
    String path = parcelPath(c);
    assertThat(call("DELETE", PARCEL, path, null, null).status()).isEqualTo(428);
    assertThat(call("DELETE", PARCEL, path, null, null, "If-Match", "*").status()).isEqualTo(400);
    Reply stale = call("DELETE", PARCEL, path, null, null, "If-Match", "\"7\"");
    assertThat(stale.status()).isEqualTo(412);
    assertThat(stale.body().get("currentVersion").longValue()).isEqualTo(1);
    Reply deleted = call("DELETE", PARCEL, path, null, null, "If-Match", "\"1\"");
    assertThat(deleted.status()).isEqualTo(204);
    assertThat(deleted.raw().body()).isEmpty();
    assertThat(call("DELETE", PARCEL, path, null, null, "If-Match", "\"1\"").status())
        .isEqualTo(404);
    assertThat(get(PARCEL, path).status()).isEqualTo(404);
  }

  // ---- CORS, OpenAPI page, unknown crs ----

  @Test
  @Order(6)
  void corsAllowsTheConfiguredOrigins() throws Exception {
    String path = parcelPath(b);
    for (String origin : List.of("http://localhost:5173", "http://editor.example.test")) {
      Reply preflight =
          call(
              "OPTIONS",
              null,
              path,
              null,
              null,
              "Origin",
              origin,
              "Access-Control-Request-Method",
              "PUT",
              "Access-Control-Request-Headers",
              "if-match,content-type");
      assertThat(preflight.status()).isEqualTo(200);
      assertThat(preflight.header("Access-Control-Allow-Origin")).isEqualTo(origin);
      assertThat(
              preflight.header("Access-Control-Allow-Headers").toLowerCase(java.util.Locale.ROOT))
          .contains("if-match")
          .contains("content-type");
      assertThat(preflight.header("Access-Control-Allow-Methods")).contains("PUT");
    }
    Reply actual = call("GET", PARCEL, path, null, null, "Origin", "http://localhost:5173");
    assertThat(actual.header("Access-Control-Allow-Origin")).isEqualTo("http://localhost:5173");
    assertThat(actual.header("Access-Control-Expose-Headers"))
        .contains("ETag")
        .contains("Location")
        .contains("Content-Crs");
    Reply other =
        call(
            "OPTIONS",
            null,
            path,
            null,
            null,
            "Origin",
            "http://elsewhere.example.test",
            "Access-Control-Request-Method",
            "PUT");
    assertThat(other.status()).isEqualTo(403);
    Reply otherHeader =
        call(
            "OPTIONS",
            null,
            path,
            null,
            null,
            "Origin",
            "http://localhost:5173",
            "Access-Control-Request-Method",
            "PUT",
            "Access-Control-Request-Headers",
            "x-other");
    assertThat(otherHeader.status()).isEqualTo(403);
  }

  @Test
  @Order(7)
  void openApiPageAndUndeclaredErrors() throws Exception {
    Reply docs = get(null, "/v3/api-docs");
    assertThat(docs.status()).isEqualTo(200);
    assertThat(docs.body().path("paths").has("/datasets/{datasetId}/parcels/{parcelId}/split"))
        .isTrue();
    assertThat(get(null, "/swagger-ui/index.html").status()).isEqualTo(200);
    // Contract v0.3.1 declares 400 on getParcel and listParcels (unknown crs or status).
    Reply unknownCrs = get(PARCEL, parcelPath(b) + "?crs=EPSG:31370");
    assertThat(unknownCrs.status()).isEqualTo(400);
    assertThat(unknownCrs.body().get("type").stringValue())
        .isEqualTo("urn:parcel-service:problem:bad-request");
    assertThat(get(PARCELS, "/datasets/" + dataset + "/parcels?crs=EPSG:31370").status())
        .isEqualTo(400);
    assertThat(get(PARCELS, "/datasets/" + dataset + "/parcels?status=retired").status())
        .isEqualTo(400);
    assertThat(call("POST", null, "/datasets", "{'name':'x'}", "text/plain").status())
        .isEqualTo(415);
  }

  // ---- coverage ----

  @Test
  @Order(100)
  void everyResponseConformsAndEveryDeclaredResponseWasProduced() {
    assertThat(violations).as("contract violations").isEmpty();
    assertThat(contract.seen()).containsExactlyInAnyOrderElementsOf(contract.declared());
    assertThat(problemTypes)
        .contains(
            PARCELS + " 422 urn:parcel-service:problem:invalid-geometry",
            PARCELS + " 422 urn:parcel-service:problem:overlap",
            PARCEL + " 422 urn:parcel-service:problem:invalid-geometry",
            PARCEL + " 422 urn:parcel-service:problem:overlap",
            SPLIT + " 422 urn:parcel-service:problem:invalid-split",
            SPLIT + " 422 urn:parcel-service:problem:overlap",
            PARCEL + " 409 urn:parcel-service:problem:retired",
            PARCEL + " 409 urn:parcel-service:problem:has-children",
            PARCEL + " 409 urn:parcel-service:problem:has-parent",
            SPLIT + " 409 urn:parcel-service:problem:retired");
    System.out.println(
        "contract coverage: " + contract.seen().size() + " (operation, status) pairs");
  }

  @AfterAll
  void report() {
    violations.forEach(v -> System.out.println("VIOLATION " + v));
  }
}
