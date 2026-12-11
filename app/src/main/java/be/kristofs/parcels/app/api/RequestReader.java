package be.kristofs.parcels.app.api;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads request bodies into request records, checking only the JSON shape of the contract's request
 * schemas. Every violation is a 400 {@code bad-request}; geometric rules (ring size, closure,
 * holes, coordinates) are left for the geometry checks (422).
 *
 * <p>Bodies are read as a JSON tree with floats as {@link BigDecimal}, so an EPSG:3812 coordinate
 * keeps the exact decimals the client sent (a fourth decimal is refused, never rounded away by a
 * double). Duplicate keys and trailing content are refused.
 */
final class RequestReader {

  static final int MAX_NAME = 200;
  static final int MAX_DESCRIPTION = 2000;
  static final int MAX_LINES = 32;

  /** Hard cap on the positions read per line (core refuses more than 64 as cut-point-count). */
  static final int MAX_READ_POSITIONS = 10_000;

  /** PostgreSQL {@code numeric}: at most 131072 digits before and 16383 after the decimal point. */
  static final int MAX_NUMERIC_INTEGER_DIGITS = 131_072;

  static final int MAX_NUMERIC_SCALE = 16_383;

  private static final JsonMapper MAPPER =
      JsonMapper.builder()
          .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .build();

  private RequestReader() {}

  /** A position as sent: two numbers in the request CRS. */
  record Position(BigDecimal x, BigDecimal y) {}

  /** {@code ParcelInput}: the polygon's rings as sent, and the properties. */
  record ParcelInput(
      List<List<Position>> rings,
      String name,
      @Nullable String description,
      @Nullable BigDecimal declaredAreaM2) {
    ParcelInput {
      rings = List.copyOf(rings);
    }
  }

  /**
   * {@code SplitPlan}: each line any number of positions up to {@value #MAX_READ_POSITIONS}; core
   * refuses fewer than 2 or more than 64 as {@code cut-point-count} (contract v0.4.1).
   */
  record SplitPlanInput(List<List<Position>> lines) {
    SplitPlanInput {
      lines = List.copyOf(lines);
    }
  }

  /** {@code DatasetCreate}. */
  record DatasetInput(String name) {}

  static ParcelInput parcel(byte[] body) {
    JsonNode root = object(parse(body), "the body");
    constant(root, "type", "Feature", "the body");
    JsonNode geometry = object(required(root, "geometry", "the Feature"), "geometry");
    constant(geometry, "type", "Polygon", "geometry");
    JsonNode coordinates = array(required(geometry, "coordinates", "geometry"), "coordinates");
    List<List<Position>> rings = new ArrayList<>();
    for (int r = 0; r < coordinates.size(); r++) {
      JsonNode ring = array(coordinates.get(r), "coordinates[" + r + "]");
      List<Position> positions = new ArrayList<>();
      for (int i = 0; i < ring.size(); i++) {
        positions.add(position(ring.get(i), "coordinates[" + r + "][" + i + "]"));
      }
      rings.add(positions);
    }
    JsonNode properties = object(required(root, "properties", "the Feature"), "properties");
    onlyKeys(properties, Set.of("name", "description", "declaredAreaM2"), "properties");
    String name = text(required(properties, "name", "properties"), "properties.name", 1, MAX_NAME);
    String description = null;
    JsonNode d = properties.get("description");
    if (d != null && !d.isNull()) {
      description = text(d, "properties.description", 0, MAX_DESCRIPTION);
    }
    BigDecimal declared = null;
    JsonNode a = properties.get("declaredAreaM2");
    if (a != null && !a.isNull()) {
      if (!a.isNumber()) {
        throw ApiProblem.badRequest("properties.declaredAreaM2 must be a number or null");
      }
      declared = a.decimalValue();
      if (declared.signum() <= 0) {
        throw ApiProblem.badRequest("properties.declaredAreaM2 must be greater than 0");
      }
      if (declared.scale() > MAX_NUMERIC_SCALE
          || declared.precision() - declared.scale() > MAX_NUMERIC_INTEGER_DIGITS) {
        throw ApiProblem.badRequest("properties.declaredAreaM2 is out of range");
      }
    }
    return new ParcelInput(rings, name, description, declared);
  }

  static SplitPlanInput splitPlan(byte[] body) {
    JsonNode root = object(parse(body), "the body");
    onlyKeys(root, Set.of("lines"), "the split plan");
    JsonNode lines = array(required(root, "lines", "the split plan"), "lines");
    if (lines.size() > MAX_LINES) {
      throw ApiProblem.badRequest("a split plan has at most " + MAX_LINES + " lines");
    }
    List<List<Position>> out = new ArrayList<>();
    for (int l = 0; l < lines.size(); l++) {
      String where = "lines[" + l + "]";
      JsonNode line = object(lines.get(l), where);
      constant(line, "type", "LineString", where);
      JsonNode coordinates = array(required(line, "coordinates", where), where + ".coordinates");
      if (coordinates.size() > MAX_READ_POSITIONS) {
        throw ApiProblem.badRequest(
            where + ".coordinates has more than " + MAX_READ_POSITIONS + " positions");
      }
      List<Position> positions = new ArrayList<>();
      for (int i = 0; i < coordinates.size(); i++) {
        positions.add(position(coordinates.get(i), where + ".coordinates[" + i + "]"));
      }
      out.add(List.copyOf(positions));
    }
    return new SplitPlanInput(out);
  }

  static DatasetInput dataset(byte[] body) {
    JsonNode root = object(parse(body), "the body");
    onlyKeys(root, Set.of("name"), "the dataset");
    return new DatasetInput(text(required(root, "name", "the dataset"), "name", 1, MAX_NAME));
  }

  private static JsonNode parse(byte[] body) {
    if (body.length == 0) {
      throw ApiProblem.badRequest("the request body is empty");
    }
    try {
      return MAPPER.readTree(body);
    } catch (JacksonException e) {
      throw ApiProblem.badRequest("the request body is not valid JSON: " + e.getOriginalMessage());
    }
  }

  private static Position position(JsonNode node, String where) {
    if (!node.isArray() || node.size() != 2 || !node.get(0).isNumber() || !node.get(1).isNumber()) {
      throw ApiProblem.badRequest(where + " must be a position of exactly two numbers");
    }
    return new Position(node.get(0).decimalValue(), node.get(1).decimalValue());
  }

  private static JsonNode required(JsonNode object, String key, String where) {
    JsonNode value = object.get(key);
    if (value == null) {
      throw ApiProblem.badRequest(where + " needs '" + key + "'");
    }
    return value;
  }

  private static JsonNode object(JsonNode node, String where) {
    if (!node.isObject()) {
      throw ApiProblem.badRequest(where + " must be a JSON object");
    }
    return node;
  }

  private static JsonNode array(JsonNode node, String where) {
    if (!node.isArray()) {
      throw ApiProblem.badRequest(where + " must be an array");
    }
    return node;
  }

  private static void constant(JsonNode object, String key, String expected, String where) {
    JsonNode value = required(object, key, where);
    if (!value.isString() || !expected.equals(value.stringValue())) {
      throw ApiProblem.badRequest(where + "." + key + " must be \"" + expected + "\"");
    }
  }

  private static String text(JsonNode node, String where, int min, int max) {
    if (!node.isString()) {
      throw ApiProblem.badRequest(where + " must be a string");
    }
    String s = node.stringValue();
    int length = s.codePointCount(0, s.length());
    if (length < min || length > max) {
      throw ApiProblem.badRequest(where + " must have " + min + " to " + max + " characters");
    }
    // PostgreSQL text cannot hold U+0000, and an unpaired surrogate would be stored as '?'.
    if (s.codePoints().anyMatch(c -> c == 0 || Character.getType(c) == Character.SURROGATE)) {
      throw ApiProblem.badRequest(where + " must not contain U+0000 or unpaired surrogates");
    }
    return s;
  }

  private static void onlyKeys(JsonNode object, Set<String> allowed, String where) {
    for (Map.Entry<String, JsonNode> e : object.properties()) {
      if (!allowed.contains(e.getKey())) {
        throw ApiProblem.badRequest(where + " has an unknown field '" + e.getKey() + "'");
      }
    }
  }
}
