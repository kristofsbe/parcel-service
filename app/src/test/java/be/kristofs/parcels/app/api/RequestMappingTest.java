package be.kristofs.parcels.app.api;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import be.kristofs.parcels.app.api.RequestReader.ParcelInput;
import be.kristofs.parcels.app.api.dto.Dtos;
import be.kristofs.parcels.core.geometry.CanonicalGrid;
import be.kristofs.parcels.core.geometry.GeometryRules;
import be.kristofs.parcels.core.geometry.ValidPolygon;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.locationtech.jts.geom.Coordinate;
import org.springframework.mock.web.MockHttpServletRequest;

/** Request shape (400), geometry mapping (422 reasons in check order) and If-Match parsing. */
class RequestMappingTest {

  private static final GeometryRules RULES = GeometryRules.DEFAULT;

  private static byte[] json(String s) {
    return s.replace('\'', '"').getBytes(StandardCharsets.UTF_8);
  }

  private static String feature(String coordinates, String properties) {
    return "{'type':'Feature','geometry':{'type':'Polygon','coordinates':"
        + coordinates
        + "},'properties':"
        + properties
        + "}";
  }

  /** A 10 m square at (650000, 670000), EPSG:3812, closed. */
  private static final String SQUARE =
      "[[[650000,670000],[650010,670000],[650010,670010],[650000,670010],[650000,670000]]]";

  private static ApiProblem problem(Runnable r) {
    ApiProblem p = catchThrowableOfType(ApiProblem.class, r::run);
    assertThat(p).as("expected a problem").isNotNull();
    return p;
  }

  private static String reasonCode(Runnable r) {
    ApiProblem p = problem(r);
    assertThat(p.type()).isEqualTo(ProblemType.INVALID_GEOMETRY);
    List<?> reasons = requireNonNull(p.body(null).reasons());
    assertThat(reasons).hasSize(1);
    return ((Dtos.GeometryReason) reasons.get(0)).code();
  }

  private static ValidPolygon lambert(String coordinates) {
    ParcelInput in = RequestReader.parcel(json(feature(coordinates, "{'name':'P'}")));
    return new GeoMapper(Crs.LAMBERT_2008).polygon(in.rings(), RULES);
  }

  // ---- 400: JSON shape ----

  @Test
  void aWellFormedFeatureIsRead() {
    ParcelInput in =
        RequestReader.parcel(
            json(
                feature(SQUARE, "{'name':'P-1','description':null,'declaredAreaM2':99.50}")
                    .replace("{'type':'Feature'", "{'id':'ignored','type':'Feature'")));
    assertThat(in.name()).isEqualTo("P-1");
    assertThat(in.description()).isNull();
    assertThat(in.declaredAreaM2()).isEqualByComparingTo("99.5");
    assertThat(in.rings()).hasSize(1);
    assertThat(in.rings().get(0)).hasSize(5);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "not json",
        "[]",
        "{'type':'Feature'}",
        "{'type':'Feature','geometry':{'type':'Polygon','coordinates':[]}}",
        "{'type':'feature','geometry':{'type':'Polygon','coordinates':[]},'properties':{'name':'P'}}",
        "{'type':'Feature','geometry':{'type':'MultiPolygon','coordinates':[]},'properties':{'name':'P'}}",
        "{'type':'Feature','geometry':{'type':'Polygon','coordinates':[[[1,2,3]]]},'properties':{'name':'P'}}",
        "{'type':'Feature','geometry':{'type':'Polygon','coordinates':[[[1]]]},'properties':{'name':'P'}}",
        "{'type':'Feature','geometry':{'type':'Polygon','coordinates':[[['1',2]]]},'properties':{'name':'P'}}",
        "{'type':'Feature','geometry':{'type':'Polygon','coordinates':[[1,2]]},'properties':{'name':'P'}}",
        "{'type':'Feature','geometry':{'type':'Polygon','coordinates':{}},'properties':{'name':'P'}}",
        "{'type':'Feature','geometry':{'type':'Polygon','coordinates':[]},'properties':{}}",
        "{'type':'Feature','geometry':{'type':'Polygon','coordinates':[]},'properties':{'name':''}}",
        "{'type':'Feature','geometry':{'type':'Polygon','coordinates':[]},'properties':{'name':5}}",
        "{'type':'Feature','geometry':{'type':'Polygon','coordinates':[]},'properties':{'name':'P','x':1}}",
        "{'type':'Feature','geometry':{'type':'Polygon','coordinates':[]},'properties':{'name':'P','declaredAreaM2':0}}",
        "{'type':'Feature','geometry':{'type':'Polygon','coordinates':[]},'properties':{'name':'P','declaredAreaM2':'5'}}",
        "{'type':'Feature','geometry':{'type':'Polygon','coordinates':[]},'properties':{'name':'P','description':7}}",
        "{'type':'Feature','geometry':{'type':'Polygon','coordinates':[]},'properties':{'name':'P'}} {}",
        "{'type':'Feature','type':'Feature','geometry':{'type':'Polygon','coordinates':[]},'properties':{'name':'P'}}"
      })
  void shapeErrorsAreBadRequests(String body) {
    assertThat(problem(() -> RequestReader.parcel(json(body))).type())
        .isEqualTo(ProblemType.BAD_REQUEST);
  }

  @Test
  void nameAndDescriptionLengthsCountCharacters() {
    String name200 = "é".repeat(200);
    assertThat(RequestReader.parcel(json(feature("[]", "{'name':'" + name200 + "'}"))).name())
        .hasSize(200);
    assertThat(
            problem(() -> RequestReader.parcel(json(feature("[]", "{'name':'" + name200 + "x'}"))))
                .type())
        .isEqualTo(ProblemType.BAD_REQUEST);
    assertThat(
            problem(() ->
                    RequestReader.parcel(
                        json(
                            feature(
                                "[]", "{'name':'P','description':'" + "d".repeat(2001) + "'}"))))
                .type())
        .isEqualTo(ProblemType.BAD_REQUEST);
  }

  /** PostgreSQL text cannot store U+0000; an unpaired surrogate would come back as '?'. */
  @Test
  void textThatTheDatabaseCannotStoreIsABadRequest() {
    for (String bad : List.of("a\\u0000b", "a\\ud800b", "a\\udc00b")) {
      assertThat(
              problem(() -> RequestReader.parcel(json(feature(SQUARE, "{'name':'" + bad + "'}"))))
                  .type())
          .as(bad)
          .isEqualTo(ProblemType.BAD_REQUEST);
      assertThat(
              problem(() ->
                      RequestReader.parcel(
                          json(feature(SQUARE, "{'name':'P','description':'" + bad + "'}"))))
                  .type())
          .as(bad)
          .isEqualTo(ProblemType.BAD_REQUEST);
      assertThat(problem(() -> RequestReader.dataset(json("{'name':'" + bad + "'}"))).type())
          .as(bad)
          .isEqualTo(ProblemType.BAD_REQUEST);
    }
    String pair = "\\ud83d\\ude00"; // one supplementary character, a valid pair
    assertThat(RequestReader.parcel(json(feature(SQUARE, "{'name':'" + pair + "'}"))).name())
        .isEqualTo("\ud83d\ude00");
  }

  /** PostgreSQL numeric: up to 131072 digits before the decimal point and 16383 after. */
  @ParameterizedTest
  @ValueSource(strings = {"1e131072", "1.5e-16383", "1e-16384", "1e999999999"})
  void aDeclaredAreaTheDatabaseCannotStoreIsABadRequest(String value) {
    assertThat(
            problem(() ->
                    RequestReader.parcel(
                        json(feature(SQUARE, "{'name':'P','declaredAreaM2':" + value + "}"))))
                .type())
        .isEqualTo(ProblemType.BAD_REQUEST);
  }

  @ParameterizedTest
  @ValueSource(strings = {"1e131071", "1e-16383", "12.5"})
  void aDeclaredAreaInRangeIsKeptExactly(String value) {
    assertThat(
            RequestReader.parcel(
                    json(feature(SQUARE, "{'name':'P','declaredAreaM2':" + value + "}")))
                .declaredAreaM2())
        .isEqualByComparingTo(value);
  }

  @Test
  void splitPlanAndDatasetShapes() {
    String line = "{'type':'LineString','coordinates':[[1,2],[3,4]]}";
    assertThat(RequestReader.splitPlan(json("{'lines':[]}")).lines()).isEmpty();
    assertThat(RequestReader.splitPlan(json("{'lines':[" + line + "]}")).lines()).hasSize(1);
    String max = String.join(",", java.util.Collections.nCopies(32, line));
    assertThat(RequestReader.splitPlan(json("{'lines':[" + max + "]}")).lines()).hasSize(32);
    String bent = "{'type':'LineString','coordinates':[[1,2],[3,4],[5,6]]}";
    assertThat(RequestReader.splitPlan(json("{'lines':[" + bent + "]}")).lines().get(0)).hasSize(3);
    // Any count up to the reader's cap: core refuses fewer than 2 or more than 64
    // (cut-point-count).
    for (int count : List.of(0, 1, 65, RequestReader.MAX_READ_POSITIONS)) {
      String positions = String.join(",", java.util.Collections.nCopies(count, "[1,2]"));
      assertThat(
              RequestReader.splitPlan(
                      json("{'lines':[{'type':'LineString','coordinates':[" + positions + "]}]}"))
                  .lines()
                  .get(0))
          .hasSize(count);
    }
    String tooMany =
        String.join(
            ",", java.util.Collections.nCopies(RequestReader.MAX_READ_POSITIONS + 1, "[1,2]"));
    for (String bad :
        List.of(
            "{'lines':[" + max + "," + line + "]}",
            "{'lines':[{'type':'LineString','coordinates':[" + tooMany + "]}]}",
            "{'lines':[{'type':'LineString','coordinates':[[1,2],[3,4],[5]]}]}",
            "{'lines':[{'type':'Line','coordinates':[[1,2],[3,4]]}]}",
            "{'lines':[" + line + "],'extra':1}",
            "{}",
            "{'lines':{}}")) {
      assertThat(problem(() -> RequestReader.splitPlan(json(bad))).type())
          .as(bad)
          .isEqualTo(ProblemType.BAD_REQUEST);
    }
    assertThat(RequestReader.dataset(json("{'name':'D'}")).name()).isEqualTo("D");
    for (String bad : List.of("{}", "{'name':''}", "{'name':'D','x':1}", "{'name':null}", "")) {
      assertThat(problem(() -> RequestReader.dataset(json(bad))).type())
          .as(bad)
          .isEqualTo(ProblemType.BAD_REQUEST);
    }
  }

  // ---- 422: geometry, one reason in check order ----

  @Test
  void lambertInputOnTheGridIsAcceptedExactly() {
    ValidPolygon p =
        lambert(
            "[[[650000.0010,670000],[650010.125,670000],[650010.125,670010],[650000.001,670010],"
                + "[650000.0010,670000]]]");
    assertThat(p.positions().get(0).x).isEqualTo(650000.001);
    assertThat(p.positions().get(1).x).isEqualTo(650010.125);
    assertThat(CanonicalGrid.isOnGrid(p.polygon())).isTrue();
  }

  @Test
  void aFourthDecimalIsNonIntegerCoordinateEvenWhenTheDoubleIsOnTheGrid() {
    assertThat(
            reasonCode(() ->
                lambert(
                    "[[[650000.0001,670000],[650010,670000],[650010,670010],[650000,670010],"
                        + "[650000.0001,670000]]]")))
        .isEqualTo("non-integer-coordinate");
    // 650000.0000000000000001 is the double 650000.0: refused on the decimal, not the double.
    assertThat(
            reasonCode(() ->
                lambert(
                    "[[[650000.0000000000000001,670000],[650010,670000],[650010,670010],"
                        + "[650000,670010],[650000.0000000000000001,670000]]]")))
        .isEqualTo("non-integer-coordinate");
  }

  @Test
  void parseChecksComeFirstInFixtureOrder() {
    // Fewer than 4 positions beats everything.
    assertThat(
            reasonCode(
                () -> lambert("[[[650000.0001,670000],[650010,670000],[650000.0001,670000]]]")))
        .isEqualTo("geojson-invalid");
    assertThat(reasonCode(() -> lambert("[]"))).isEqualTo("geojson-invalid");
    // Not closed beats non-integer coordinates; the position is the last one, as sent.
    ApiProblem notClosed =
        problem(() ->
            lambert(
                "[[[650000.0001,670000],[650010,670000],[650010,670010],[650000,670010],"
                    + "[650000,670000.5]]]"));
    Dtos.GeometryReason r =
        (Dtos.GeometryReason) requireNonNull(notClosed.body(null).reasons()).get(0);
    assertThat(r.code()).isEqualTo("not-closed");
    assertThat(r.position()).containsExactly(new BigDecimal("650000"), new BigDecimal("670000.5"));
    // Holes after closure.
    assertThat(
            reasonCode(() ->
                lambert(
                    SQUARE.replace(
                        "]]]",
                        "]],[[650001,670001],[650002,670001],[650002,670002],[650001,670001]]]"))))
        .isEqualTo("holes-not-supported");
    // A huge exponent is not finite as a double.
    assertThat(reasonCode(() -> lambert(SQUARE.replace("650010,670010", "1e400,670010"))))
        .isEqualTo("geojson-invalid");
  }

  @Test
  void coreRulesAfterTheParseChecks() {
    assertThat(reasonCode(() -> lambert(SQUARE.replace("650010,670010", "650010,670010.0001"))))
        .isEqualTo("non-integer-coordinate");
    assertThat(reasonCode(() -> lambert("[[[1,1],[11,1],[11,11],[1,11],[1,1]]]")))
        .isEqualTo("out-of-extent");
    assertThat(
            reasonCode(() ->
                lambert(
                    "[[[650000,670000],[650010,670010],[650010,670000],[650000,670010],"
                        + "[650000,670000]]]")))
        .isEqualTo("self-intersection");
    assertThat(
            reasonCode(() ->
                lambert(
                    "[[[650000,670000],[650000.5,670000],[650000.5,670000.5],[650000,670000.5],"
                        + "[650000,670000]]]")))
        .isEqualTo("below-minimum-area");
    ApiProblem p = problem(() -> lambert("[[[1,1],[11,1],[11,11],[1,11],[1,1]]]"));
    Dtos.GeometryReason r = (Dtos.GeometryReason) requireNonNull(p.body(null).reasons()).get(0);
    assertThat(r.position()).isNotNull();
  }

  @Test
  void wgs84InputIsRoundedToTheGridAndOutputRoundTrips() {
    // A square of about 70 m near Brussels in degrees.
    String coords =
        "[[[4.354564341,50.804453411],[4.355564341,50.804453411],[4.355564341,50.805053411],"
            + "[4.354564341,50.805053411],[4.354564341,50.804453411]]]";
    ParcelInput in = RequestReader.parcel(json(feature(coords, "{'name':'P'}")));
    GeoMapper wgs84 = new GeoMapper(Crs.WGS84);
    ValidPolygon p = wgs84.polygon(in.rings(), RULES);
    assertThat(CanonicalGrid.isOnGrid(p.polygon())).isTrue();
    // roundtrip.json brussels: 4.354564341, 50.804453411 is grid point 649000123, 666000457.
    assertThat(p.positions())
        .anySatisfy(c -> {
          assertThat(c.x).isEqualTo(649000.123);
          assertThat(c.y).isEqualTo(666000.457);
        });
    Dtos.Polygon out = wgs84.polygon(p.polygon());
    for (List<BigDecimal> position : out.coordinates().get(0)) {
      assertThat(position.get(0).scale()).isLessThanOrEqualTo(9);
      long[] back =
          GridProjection.toGridMm(position.get(0).doubleValue(), position.get(1).doubleValue());
      assertThat(back).isNotNull();
      assertThat(p.positions())
          .anySatisfy(c ->
              assertThat(new long[] {Math.round(c.x * 1000), Math.round(c.y * 1000)})
                  .containsExactly(back));
    }
    // Lambert output of the same polygon has at most 3 decimals and no exponent.
    Dtos.Polygon lambertOut = new GeoMapper(Crs.LAMBERT_2008).polygon(p.polygon());
    assertThat(lambertOut.coordinates().get(0).get(0).get(0).toString()).doesNotContain("E");
    assertThat(lambertOut.coordinates().get(0).get(0).get(0).scale()).isBetween(0, 3);
  }

  @Test
  void cutLineCoordinatesOffTheGridBecomeNaN() {
    RequestReader.SplitPlanInput plan =
        RequestReader.splitPlan(
            json(
                "{'lines':[{'type':'LineString','coordinates':[[650000.0001,670000],[650010,670010.000]]}]}"));
    List<List<Coordinate>> lines = new GeoMapper(Crs.LAMBERT_2008).lines(plan.lines());
    assertThat(lines.get(0).get(0).x).isNaN();
    assertThat(lines.get(0).get(1).x).isEqualTo(650010.0);
    assertThat(lines.get(0).get(1).y).isEqualTo(670010.0);
  }

  @Test
  void areaIsExact() {
    ValidPolygon p =
        lambert(
            "[[[650000,670000],[650000.003,670000],[650000.003,670400.001],[650000,670400.001],[650000,670000]]]");
    assertThat(GeoMapper.areaM2(p.polygon())).isEqualByComparingTo("1.200003");
  }

  // ---- If-Match ----

  private static MockHttpServletRequest withIfMatch(String... values) {
    MockHttpServletRequest request = new MockHttpServletRequest();
    for (String v : values) {
      request.addHeader("If-Match", v);
    }
    return request;
  }

  @Test
  void ifMatchAcceptsExactlyOneStrongTag() {
    assertThat(Http.ifMatch(withIfMatch("\"3\""))).isEqualTo(3);
    assertThat(Http.ifMatch(withIfMatch(" \"12\"\t"))).isEqualTo(12);
    assertThat(Http.ifMatch(withIfMatch("\"99999999999999999999999\"")))
        .isEqualTo(Http.NO_SUCH_VERSION);
    assertThat(problem(() -> Http.ifMatch(withIfMatch())).type())
        .isEqualTo(ProblemType.PRECONDITION_REQUIRED);
    for (String bad :
        List.of(
            "*",
            "W/\"3\"",
            "\"1\", \"2\"",
            "3",
            "\"0\"",
            "\"03\"",
            "\"\"",
            "",
            "\"3",
            "\"-1\"",
            "\"1 \"",
            "\"+1\"",
            "\"1e2\"",
            "\"\u0661\"", // ARABIC-INDIC DIGIT ONE: Long.parseLong would accept it
            "\"\uFF11\"")) { // FULLWIDTH DIGIT ONE
      assertThatThrownBy(() -> Http.ifMatch(withIfMatch(bad)))
          .as(bad)
          .isInstanceOfSatisfying(
              ApiProblem.class, p -> assertThat(p.type()).isEqualTo(ProblemType.BAD_REQUEST));
    }
    assertThat(problem(() -> Http.ifMatch(withIfMatch("\"1\"", "\"1\""))).type())
        .isEqualTo(ProblemType.BAD_REQUEST);
    assertThat(Http.etag(7)).isEqualTo("\"7\"");
  }

  @Test
  void pathIdsThatAreNotUuidsAreNotFound() {
    assertThat(problem(() -> Http.id("1-1-1-1-1", "parcel")).type())
        .isEqualTo(ProblemType.NOT_FOUND);
    assertThat(Http.id("0f6c1a2e-1111-4222-8333-944455556666", "parcel"))
        .hasToString("0f6c1a2e-1111-4222-8333-944455556666");
  }

  @Test
  void unknownCrsIsABadRequest() {
    assertThat(Crs.of(null)).isEqualTo(Crs.WGS84);
    assertThat(Crs.of("EPSG:3812")).isEqualTo(Crs.LAMBERT_2008);
    assertThat(problem(() -> Crs.of("EPSG:31370")).type()).isEqualTo(ProblemType.BAD_REQUEST);
  }
}
