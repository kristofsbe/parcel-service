package be.kristofs.parcels.app.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.MediaType;

/** Request and response details shared by the controllers: ids, If-Match, ETag, media types. */
final class Http {

  static final String GEO_JSON_VALUE = "application/geo+json";
  static final MediaType GEO_JSON = MediaType.parseMediaType(GEO_JSON_VALUE);
  static final String CONTENT_CRS = "Content-Crs";

  /** A version that no parcel has: a well-formed tag too large for a {@code long}. */
  static final long NO_SUCH_VERSION = -1;

  private static final Pattern UUID_TEXT =
      Pattern.compile(
          "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

  /** Exactly one strong entity tag holding a positive decimal (contract {@code IfMatch}). */
  private static final Pattern STRONG_TAG = Pattern.compile("\"[1-9][0-9]*\"");

  private Http() {}

  /** A path id; anything that is not a UUID names no resource, so it is a 404. */
  static UUID id(String value, String what) {
    if (!UUID_TEXT.matcher(value).matches()) {
      throw ApiProblem.notFound("no " + what + " with id '" + value + "'");
    }
    return UUID.fromString(value);
  }

  /**
   * The version in {@code If-Match}. Missing: 428. Sent more than once, {@code *}, weak, a list or
   * anything else that is not one strong tag {@code "<n>"}: 400. A well-formed tag too large for a
   * version gives {@link #NO_SUCH_VERSION}, which the write then reports as stale (412).
   */
  static long ifMatch(HttpServletRequest request) {
    List<String> values = Collections.list(request.getHeaders("If-Match"));
    if (values.isEmpty()) {
      throw ApiProblem.of(
          ProblemType.PRECONDITION_REQUIRED,
          "If-Match is required: send the ETag of the version you last read");
    }
    if (values.size() > 1) {
      throw ApiProblem.badRequest("If-Match must be sent once, with one entity tag");
    }
    String value = values.get(0).strip();
    if (!STRONG_TAG.matcher(value).matches()) {
      throw ApiProblem.badRequest(
          "If-Match must be exactly one strong entity tag such as \"3\";"
              + " '*', weak tags and lists are not accepted");
    }
    try {
      return Long.parseLong(value.substring(1, value.length() - 1));
    } catch (NumberFormatException tooLarge) {
      return NO_SUCH_VERSION;
    }
  }

  /** The strong ETag of a version: the decimal in quotes. */
  static String etag(long version) {
    return "\"" + version + "\"";
  }
}
