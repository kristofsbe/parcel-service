package be.kristofs.parcels.app.api;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.dialect.Dialects;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.StringNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Checks real HTTP responses against {@code contracts/openapi.yaml}: the status is declared for the
 * operation, the media type is one the response declares, the body validates against its schema
 * (JSON Schema 2020-12, the dialect of OpenAPI 3.1 schemas, with formats asserted; {@code
 * discriminator} is only an annotation, as OpenAPI 3.1.1 states, so {@code oneOf} decides: see
 * ADR-010 for the contract's {@code OverlapGeometry} discriminator), every declared header is
 * present and valid, and a response without content has no body. Records which (operation, status)
 * pairs were seen, so a test can require that every declared one was.
 *
 * <p>networknt json-schema-validator 3.x runs on Jackson 3 ({@code tools.jackson}); nothing here
 * needs Jackson 2.
 */
final class ContractValidator {

  private static final String IRI = "https://parcel-service.test/openapi.json";
  private static final Set<String> METHODS = Set.of("get", "put", "post", "delete");

  private final JsonNode contract;
  private final SchemaRegistry registry;
  private final JsonMapper json = JsonMapper.shared();
  private final Set<String> seen = new TreeSet<>();

  ContractValidator(Path contractFile) throws IOException {
    this.contract = YAMLMapper.shared().readTree(Files.readString(contractFile));
    String document = json.writeValueAsString(contract);
    this.registry =
        SchemaRegistry.withDialect(
            Dialects.getDraft202012(),
            builder ->
                builder
                    .schemaRegistryConfig(
                        SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build())
                    .schemas(Map.of(IRI, document)));
  }

  /** Every (operationId, status) pair the contract declares. */
  Set<String> declared() {
    Set<String> out = new TreeSet<>();
    for (Map.Entry<String, JsonNode> path : contract.get("paths").properties()) {
      for (Map.Entry<String, JsonNode> op : path.getValue().properties()) {
        if (METHODS.contains(op.getKey())) {
          for (String status : op.getValue().get("responses").propertyNames()) {
            out.add(op.getValue().get("operationId").stringValue() + " " + status);
          }
        }
      }
    }
    return out;
  }

  /** The (operationId, status) pairs checked so far. */
  Set<String> seen() {
    return Set.copyOf(seen);
  }

  /**
   * Validates one response; returns the list of contract violations (empty when it conforms).
   *
   * @param pathTemplate the contract path, e.g. {@code /datasets/{datasetId}}
   */
  List<String> violations(String method, String pathTemplate, HttpResponse<String> response) {
    List<String> out = new ArrayList<>();
    JsonNode operation =
        contract.path("paths").path(pathTemplate).path(method.toLowerCase(Locale.ROOT));
    if (operation.isMissingNode()) {
      return List.of("no operation " + method + " " + pathTemplate + " in the contract");
    }
    String status = String.valueOf(response.statusCode());
    JsonNode declared = operation.path("responses").path(status);
    if (declared.isMissingNode()) {
      return List.of(
          operation.get("operationId").stringValue() + " does not declare status " + status);
    }
    seen.add(operation.get("operationId").stringValue() + " " + status);
    @Nullable String responsePointer;
    if (declared.has("$ref")) {
      responsePointer = declared.get("$ref").stringValue().substring(1);
      declared = contract.at(responsePointer);
    } else {
      responsePointer = null;
    }

    for (Map.Entry<String, JsonNode> header : declared.path("headers").properties()) {
      JsonNode headerSpec = header.getValue();
      if (headerSpec.has("$ref")) {
        headerSpec = contract.at(headerSpec.get("$ref").stringValue().substring(1));
      }
      Optional<String> value = response.headers().firstValue(header.getKey());
      if (value.isEmpty()) {
        out.add("header " + header.getKey() + " is missing");
        continue;
      }
      for (Error e :
          schemaAt(headerSpec.get("schema"), null).validate(StringNode.valueOf(value.get()))) {
        out.add("header " + header.getKey() + ": " + e);
      }
    }

    JsonNode content = declared.path("content");
    String body = response.body();
    if (content.isMissingNode()) {
      if (body != null && !body.isEmpty()) {
        out.add("status " + status + " declares no content, but the body is: " + body);
      }
      return out;
    }
    String contentType = response.headers().firstValue("Content-Type").orElse("");
    int semicolon = contentType.indexOf(';');
    String mediaType = (semicolon < 0 ? contentType : contentType.substring(0, semicolon)).trim();
    JsonNode media = content.path(mediaType);
    if (media.isMissingNode()) {
      out.add(
          "Content-Type '" + mediaType + "' is not declared; declared: " + content.propertyNames());
      return out;
    }
    @Nullable String schemaPointer =
        responsePointer == null
            ? null
            : responsePointer
                + "/content/"
                + mediaType.replace("~", "~0").replace("/", "~1")
                + "/schema";
    JsonNode instance;
    try {
      instance = json.readTree(body);
    } catch (RuntimeException e) {
      out.add("body is not JSON: " + body);
      return out;
    }
    for (Error e : schemaAt(media.get("schema"), schemaPointer).validate(instance)) {
      out.add("body " + e);
    }
    return out;
  }

  /**
   * The schema for a node: its {@code $ref} target, or the node's own location when it is inline in
   * a referenced response.
   */
  private Schema schemaAt(JsonNode schemaNode, @Nullable String inlinePointer) {
    String pointer;
    if (schemaNode.has("$ref")) {
      pointer = schemaNode.get("$ref").stringValue().substring(1);
    } else if (inlinePointer != null) {
      pointer = inlinePointer;
    } else {
      // An inline schema outside components (headers): validate it as a standalone schema.
      return registry.getSchema(schemaNode);
    }
    return registry.getSchema(SchemaLocation.of(IRI + "#" + pointer));
  }
}
