package be.kristofs.parcels.app.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The contract checker itself is not vacuous: a conforming response passes, and each kind of
 * deviation (body field, media type, header, status, problem type) is reported.
 */
class ContractValidatorTest {

  private static ContractValidator validator;

  @BeforeAll
  static void load() throws IOException {
    validator = new ContractValidator(Path.of("../contracts/openapi.yaml"));
  }

  record Response(int statusCode, HttpHeaders headers, String body)
      implements HttpResponse<String> {
    static Response of(int status, Map<String, List<String>> headers, String body) {
      return new Response(status, HttpHeaders.of(headers, (k, v) -> true), body);
    }

    @Override
    public HttpRequest request() {
      return HttpRequest.newBuilder(URI.create("http://localhost/")).build();
    }

    @Override
    public Optional<HttpResponse<String>> previousResponse() {
      return Optional.empty();
    }

    @Override
    public Optional<SSLSession> sslSession() {
      return Optional.empty();
    }

    @Override
    public URI uri() {
      return URI.create("http://localhost/");
    }

    @Override
    public HttpClient.Version version() {
      return HttpClient.Version.HTTP_1_1;
    }
  }

  private static final String PARCEL =
      """
      {"type":"Feature","id":"0f6c1a2e-1111-4222-8333-944455556666",
       "geometry":{"type":"Polygon","coordinates":[[[650000,670000],[650010,670000],[650010,670010],[650000,670000]]]},
       "properties":{"datasetId":"0f6c1a2e-1111-4222-8333-944455556667","name":"P","description":null,
         "declaredAreaM2":null,"areaM2":50,"version":1,"status":"active","parentId":null,"childIds":[],
         "createdAt":"2026-12-11T06:00:00.123456Z","updatedAt":"2026-12-11T06:00:00.123456Z"}}
      """;

  private static final Map<String, List<String>> PARCEL_HEADERS =
      Map.of(
          "Content-Type", List.of("application/geo+json"),
          "ETag", List.of("\"1\""),
          "Content-Crs", List.of("<http://www.opengis.net/def/crs/EPSG/0/3812>"));

  private static List<String> getParcel(Response r) {
    return validator.violations("GET", "/datasets/{datasetId}/parcels/{parcelId}", r);
  }

  @Test
  void aConformingParcelPasses() {
    assertThat(getParcel(Response.of(200, PARCEL_HEADERS, PARCEL))).isEmpty();
  }

  @Test
  void deviationsAreReported() {
    assertThat(getParcel(Response.of(200, PARCEL_HEADERS, PARCEL.replace("\"areaM2\":50,", ""))))
        .anySatisfy(v -> assertThat(v).contains("areaM2"));
    assertThat(
            getParcel(Response.of(200, PARCEL_HEADERS, PARCEL.replace("\"active\"", "\"gone\""))))
        .isNotEmpty();
    assertThat(
            getParcel(
                Response.of(200, PARCEL_HEADERS, PARCEL.replace("\"id\":\"0f6c", "\"id\":\"xf6c"))))
        .as("format uuid is asserted")
        .isNotEmpty();
    assertThat(
            getParcel(
                Response.of(
                    200,
                    Map.of(
                        "Content-Type",
                        List.of("application/json"),
                        "ETag",
                        List.of("\"1\""),
                        "Content-Crs",
                        List.of("x")),
                    PARCEL)))
        .anySatisfy(v -> assertThat(v).contains("not declared"));
    assertThat(
            getParcel(
                Response.of(
                    200,
                    Map.of(
                        "Content-Type",
                        List.of("application/geo+json"),
                        "Content-Crs",
                        List.of("x")),
                    PARCEL)))
        .anySatisfy(v -> assertThat(v).contains("ETag"));
    assertThat(getParcel(Response.of(201, PARCEL_HEADERS, PARCEL)))
        .anySatisfy(v -> assertThat(v).contains("does not declare status 201"));
  }

  @Test
  void problemTypesAreChecked() {
    Map<String, List<String>> problem = Map.of("Content-Type", List.of("application/problem+json"));
    String stale =
        "{\"type\":\"urn:parcel-service:problem:stale\",\"title\":\"t\",\"status\":412,\"currentVersion\":2}";
    String put = "/datasets/{datasetId}/parcels/{parcelId}";
    assertThat(validator.violations("PUT", put, Response.of(412, problem, stale))).isEmpty();
    assertThat(
            validator.violations(
                "PUT", put, Response.of(412, problem, stale.replace(",\"currentVersion\":2", ""))))
        .isNotEmpty();
    assertThat(
            validator.violations(
                "PUT",
                put,
                Response.of(
                    422,
                    problem,
                    "{\"type\":\"urn:parcel-service:problem:overlap\",\"title\":\"t\",\"status\":422}")))
        .as("overlap needs conflicts")
        .isNotEmpty();
    assertThat(validator.violations("DELETE", put, Response.of(204, Map.of(), ""))).isEmpty();
    assertThat(validator.violations("DELETE", put, Response.of(204, Map.of(), "{}"))).isNotEmpty();
  }

  private static final String OVERLAP =
      """
      {"type":"urn:parcel-service:problem:overlap","title":"t","status":422,
       "conflicts":[{"parcelId":"0f6c1a2e-1111-4222-8333-944455556666","overlapAreaM2":50,
         "overlap":{"type":"Polygon","coordinates":[[[650000,670000],[650010,670000],[650010,670010],[650000,670000]]]}}]}
      """;

  /**
   * Discriminators are enforced, not just annotations: with the {@code OverlapGeometry} mapping of
   * contract v0.3.1 removed (as in v0.3.0), the implicit mapping sends {@code "Polygon"} to the
   * parcel {@code Polygon} schema outside the {@code oneOf}, and a valid overlap is rejected.
   */
  @Test
  void discriminatorMappingsAreEnforced(@TempDir Path dir) throws IOException {
    Map<String, List<String>> problem = Map.of("Content-Type", List.of("application/problem+json"));
    String create = "/datasets/{datasetId}/parcels";
    assertThat(validator.violations("POST", create, Response.of(422, problem, OVERLAP))).isEmpty();
    assertThat(
            validator.violations(
                "POST",
                create,
                Response.of(422, problem, OVERLAP.replace("\"Polygon\"", "\"MultiPolygon\""))))
        .as("a Polygon body under the MultiPolygon tag")
        .isNotEmpty();

    String contract = Files.readString(Path.of("../contracts/openapi.yaml"));
    String mapping =
        """
                mapping:
                  Polygon: "#/components/schemas/OverlapPolygon"
                  MultiPolygon: "#/components/schemas/OverlapMultiPolygon"
        """;
    assertThat(contract).contains(mapping);
    Path withoutMapping = dir.resolve("openapi.yaml");
    Files.writeString(withoutMapping, contract.replace(mapping, ""));
    assertThat(
            new ContractValidator(withoutMapping)
                .violations("POST", create, Response.of(422, problem, OVERLAP)))
        .isNotEmpty();
  }
}
