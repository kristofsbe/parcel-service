package be.kristofs.parcels.app.differential;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.zip.GZIPInputStream;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The pinned parcel-editor fixture release, read only from the pinned files: {@code results.json}
 * and the case files come from {@code fixtures/parcel-editor/v0.2.0/}, whose sha256 sums are in
 * {@code lint/fixtures-pin.sha256}. The case files are read out of the pinned tarball itself.
 *
 * @param results parcel-geom's published {@code results.json}
 * @param resultsSha256 sha256 of {@code results.json} as read
 * @param cases the release's case files by name ({@code validate.json}, ...), from the tarball
 */
record Corpus(JsonNode results, String resultsSha256, Map<String, JsonNode> cases) {

  static final String VERSION = "0.2.0";
  static final String RELEASE = "fixtures/parcel-editor/v" + VERSION;
  static final String RESULTS = RELEASE + "/results.json";
  static final String TARBALL = RELEASE + "/parcel-fixtures-" + VERSION + ".tar.gz";
  static final String PINS = "lint/fixtures-pin.sha256";

  static final JsonMapper JSON =
      JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

  /** The repository root: the nearest parent of the working directory with the pin file. */
  static Path repoRoot() {
    Path dir = Path.of("").toAbsolutePath();
    for (Path d = dir; d != null; d = d.getParent()) {
      if (Files.isRegularFile(d.resolve(PINS))) {
        return d;
      }
    }
    throw new IllegalStateException("no " + PINS + " above " + dir);
  }

  /**
   * Checks the pin and loads the corpus; throws with every pin problem listed if the release files
   * do not match.
   */
  static Corpus load(Path root) {
    List<String> problems = verifyPin(root);
    if (!problems.isEmpty()) {
      throw new AssertionError("fixture pin check failed:\n  " + String.join("\n  ", problems));
    }
    byte[] results = read(root.resolve(RESULTS));
    Map<String, JsonNode> cases = new LinkedHashMap<>();
    untar(read(root.resolve(TARBALL)))
        .forEach((name, bytes) -> {
          if (name.startsWith("fixtures/")
              && name.endsWith(".json")
              && name.indexOf('/', "fixtures/".length()) < 0) {
            cases.put(name.substring("fixtures/".length()), JSON.readTree(bytes));
          }
        });
    return new Corpus(JSON.readTree(results), sha256(results), cases);
  }

  /**
   * The service's own case files with polyline cuts (contract v0.4.0), not part of the pinned
   * release: {@code fixtures/extra/cut.json} and {@code split-plan.json}, keyed {@code extra/...}.
   * Their expected values are worked out by hand.
   */
  static Map<String, JsonNode> extra(Path root) {
    Map<String, JsonNode> out = new LinkedHashMap<>();
    for (String name : List.of("cut.json", "split-plan.json")) {
      out.put("extra/" + name, JSON.readTree(read(root.resolve("fixtures/extra/" + name))));
    }
    return out;
  }

  /**
   * Pin integrity, no network: {@code results.json} and the tarball match {@code
   * lint/fixtures-pin.sha256}; {@code results.json} names this fixtures version and the sha256 of
   * every case file in the tarball; the committed {@code fixtures/} tree equals the tarball.
   *
   * @return one line per problem, empty if the pin holds
   */
  static List<String> verifyPin(Path root) {
    List<String> problems = new ArrayList<>();
    Map<String, String> pins = new LinkedHashMap<>();
    for (String line : readString(root.resolve(PINS)).lines().toList()) {
      String[] parts = line.trim().split("\\s+", 2);
      if (parts.length == 2) {
        pins.put(parts[1], parts[0]);
      }
    }
    byte[] results = read(root.resolve(RESULTS));
    byte[] tarball = read(root.resolve(TARBALL));
    checkPinned(problems, pins, RESULTS, results);
    checkPinned(problems, pins, TARBALL, tarball);

    Map<String, byte[]> tar = untar(tarball);
    JsonNode doc = JSON.readTree(results);
    String version = doc.path("fixturesVersion").asString("");
    byte[] versionFile = tar.get("fixtures/VERSION");
    String tarVersion =
        versionFile == null ? "" : new String(versionFile, StandardCharsets.UTF_8).trim();
    if (!VERSION.equals(version) || !VERSION.equals(tarVersion)) {
      problems.add(
          "fixturesVersion: results.json says '%s', tarball VERSION '%s', pinned folder %s"
              .formatted(version, tarVersion, VERSION));
    }
    TreeSet<String> caseFiles = new TreeSet<>();
    tar.keySet().stream()
        .filter(n -> n.matches("fixtures/[^/]+\\.json"))
        .forEach(n -> caseFiles.add(n.substring("fixtures/".length())));
    TreeSet<String> named = new TreeSet<>(doc.path("fixturesSha256").propertyNames());
    if (!named.equals(caseFiles)) {
      problems.add("fixturesSha256 names %s, the tarball holds %s".formatted(named, caseFiles));
    }
    for (String file : named) {
      String want = doc.path("fixturesSha256").path(file).asString("");
      byte[] inTar = tar.get("fixtures/" + file);
      String got = inTar == null ? "(missing)" : sha256(inTar);
      if (!want.equals(got)) {
        problems.add(
            "fixturesSha256[%s]: results.json says %s, tarball has %s".formatted(file, want, got));
      }
    }
    tar.forEach((name, bytes) -> {
      Path committed = root.resolve(RELEASE).resolve(name);
      if (!Files.isRegularFile(committed)) {
        problems.add("committed tree lacks " + name + " from the tarball");
      } else if (!sha256(read(committed)).equals(sha256(bytes))) {
        problems.add("committed " + name + " differs from the tarball");
      }
    });
    return problems;
  }

  private static void checkPinned(
      List<String> problems, Map<String, String> pins, String path, byte[] bytes) {
    String pinned = pins.get(path);
    String actual = sha256(bytes);
    if (pinned == null) {
      problems.add(path + " is not in " + PINS);
    } else if (!pinned.equals(actual)) {
      problems.add("%s sha256 is %s, %s pins %s".formatted(path, actual, PINS, pinned));
    }
  }

  /** Regular files of a ustar tar.gz, by path. */
  static Map<String, byte[]> untar(byte[] tarGz) {
    Map<String, byte[]> out = new LinkedHashMap<>();
    try (InputStream in = new GZIPInputStream(new java.io.ByteArrayInputStream(tarGz))) {
      byte[] all = in.readAllBytes();
      int pos = 0;
      while (pos + 512 <= all.length) {
        String name = field(all, pos, 100);
        if (name.isEmpty()) {
          break;
        }
        String prefix = field(all, pos + 345, 155);
        long size = Long.parseLong(field(all, pos + 124, 12).trim(), 8);
        char type = (char) all[pos + 156];
        int data = pos + 512;
        if (type == '0' || type == '\0') {
          String path = prefix.isEmpty() ? name : prefix + "/" + name;
          ByteArrayOutputStream file = new ByteArrayOutputStream();
          file.write(all, data, Math.toIntExact(size));
          out.put(path, file.toByteArray());
        } else if (type != '5') {
          throw new IllegalStateException("unsupported tar entry type " + type + " for " + name);
        }
        pos = data + Math.toIntExact((size + 511) / 512 * 512);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out;
  }

  private static String field(byte[] header, int offset, int length) {
    int end = offset;
    while (end < offset + length && header[end] != 0) {
      end++;
    }
    return new String(header, offset, end - offset, StandardCharsets.US_ASCII);
  }

  static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static byte[] read(Path path) {
    try {
      return Files.readAllBytes(path);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String readString(Path path) {
    return new String(read(path), StandardCharsets.UTF_8);
  }
}
