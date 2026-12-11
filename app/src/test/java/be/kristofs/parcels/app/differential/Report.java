package be.kristofs.parcels.app.differential;

import be.kristofs.parcels.app.differential.Differential.Aspect;
import be.kristofs.parcels.app.differential.Differential.Outcome;
import be.kristofs.parcels.app.differential.Differential.Row;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Writes {@code differential.json} (one row per case) and {@code differential.md}. */
final class Report {

  static final String TOLERANCE_AREA_MM =
      "exact: results.json area2Mm2 = core twiceAreaMm2 = PostGIS numeric shoelace over geom_mm"
          + " = ST_Area(geom_mm) * 2 (the last exact when every partial sum of PostGIS's shoelace is"
          + " below 2^53, else within 2 n ulp(S))";
  static final String TOLERANCE_AREA_METRES =
      "|ST_Area(geom) * 2e6 - exact| <= 4 eps (n W + 2 P) + 4 n u S, eps = ulp(2^20 m) in mm,"
          + " u = 2^-53, W width and P perimeter in mm, S = sum |x_i - x_0| |y_(i-1) - y_(i+1)|";
  static final String TOLERANCE_ST_SPLIT =
      "per piece |ST_Split area - core area| (doubled mm², sorted) <= k sqrt(2)/2 (P + 2k) / 2"
          + " + the metre bound, k = inserted points";

  private static final JsonMapper JSON =
      JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

  private Report() {}

  /** Cases of one file and the verdicts per aspect. */
  record FileCounts(
      int cases,
      int compared,
      int skipped,
      int validityAgree,
      int areaAgree,
      int areaNotApplicable,
      int splitAgree,
      int splitNotApplicable,
      int disagree,
      int allowlisted) {}

  /** Per file, sorted by name. */
  static Map<String, FileCounts> counts(Outcome o) {
    Map<String, FileCounts> out = new TreeMap<>();
    o.fixtureCounts()
        .forEach((file, n) -> {
          List<Row> rows = o.rows().stream().filter(r -> r.file().equals(file)).toList();
          int skipped = (int) o.skipped().stream().filter(k -> k.file().equals(file)).count();
          List<Aspect> all = new ArrayList<>();
          rows.forEach(r -> {
            all.add(r.validity());
            all.add(r.area());
            all.add(r.split());
          });
          out.put(
              file,
              new FileCounts(
                  n,
                  rows.size(),
                  skipped,
                  count(rows, Row::validity, Differential.AGREE),
                  count(rows, Row::area, Differential.AGREE),
                  count(rows, Row::area, Differential.NOT_APPLICABLE),
                  count(rows, Row::split, Differential.AGREE),
                  count(rows, Row::split, Differential.NOT_APPLICABLE),
                  (int) all.stream().filter(x -> x.verdict().equals(Differential.DISAGREE)).count(),
                  (int)
                      all.stream()
                          .filter(x -> x.verdict().equals(Differential.ALLOWLISTED))
                          .count()));
        });
    return out;
  }

  private static int count(List<Row> rows, Function<Row, Aspect> aspect, String verdict) {
    return (int) rows.stream().filter(r -> aspect.apply(r).verdict().equals(verdict)).count();
  }

  static void write(
      Path dir,
      Outcome o,
      Corpus corpus,
      String postgisVersion,
      String serverVersion,
      String mmExpression,
      Map<String, Differential.Allowed> allowlist) {
    Map<String, Object> doc = new LinkedHashMap<>();
    doc.put("test", DifferentialIT.class.getName());
    doc.put("postgis", Map.of("postgisFullVersion", postgisVersion, "server", serverVersion));
    doc.put("geomMmExpression", mmExpression);
    JsonNode gen = corpus.results().path("generator");
    Map<String, Object> fixtures = new LinkedHashMap<>();
    fixtures.put("version", Corpus.VERSION);
    fixtures.put("results", Corpus.RESULTS);
    fixtures.put("resultsSha256", corpus.resultsSha256());
    fixtures.put("pinnedIn", Corpus.PINS);
    fixtures.put(
        "generator",
        gen.path("package").asString()
            + " "
            + gen.path("version").asString()
            + " ("
            + gen.path("gitSha").asString()
            + ")");
    doc.put("fixtures", fixtures);
    Map<String, Object> tolerances = new LinkedHashMap<>();
    tolerances.put("areaMm", TOLERANCE_AREA_MM);
    tolerances.put("areaMetres", TOLERANCE_AREA_METRES);
    tolerances.put("stSplit", TOLERANCE_ST_SPLIT);
    tolerances.put("offGridMm", Postgis.Facts.OFF_GRID_MM);
    doc.put("tolerances", tolerances);
    doc.put("reasonMap", new TreeMap<>(Differential.REASON_MAP));
    doc.put("parcelOnlyReasons", Differential.PARCEL_ONLY.stream().sorted().toList());
    doc.put("allowlist", allowlist);
    doc.put("verdict", disagreements(o).isEmpty() ? "agree" : "disagree");
    doc.put("counts", counts(o));
    doc.put("stats", stats(o.stats()));
    doc.put("structural", o.structural());
    doc.put("cases", o.rows());
    doc.put("skipped", o.skipped());
    try {
      Files.createDirectories(dir);
      Files.writeString(
          dir.resolve("differential.json"), JSON.writeValueAsString(doc), StandardCharsets.UTF_8);
      Files.writeString(
          dir.resolve("differential.md"),
          markdown(o, corpus, postgisVersion, allowlist),
          StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static List<String> disagreements(Outcome o) {
    List<String> out = new ArrayList<>(o.structural());
    o.rows().forEach(r -> out.addAll(r.disagreements()));
    return out;
  }

  static Map<String, Object> stats(Differential.Stats s) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("metresAreaMaxErrorMm2", s.metresAreaMaxErrorMm2);
    m.put("metresAreaMaxErrorOverBound", s.metresAreaMaxRatio);
    m.put("geosMmAreasExact", s.geosMmAreasExact);
    m.put("geosMmAreasBeyond2Pow53", s.geosMmAreasBeyond2Pow53);
    m.put("stSplitCompared", s.splitCompared);
    m.put("stSplitMaxDiffMm2", s.splitMaxDiffMm2);
    m.put("stSplitMaxDiffOverBound", s.splitMaxRatio);
    m.put("polygonizeCompared", s.polygonizeCompared);
    m.put("disjointPairsChecked", s.pairsChecked);
    m.put("pairsOverlappingOnMetreDoublesOnly", s.pairsOverlappingInMetres);
    return m;
  }

  private static String markdown(
      Outcome o,
      Corpus corpus,
      String postgisVersion,
      Map<String, Differential.Allowed> allowlist) {
    StringBuilder md = new StringBuilder();
    md.append("# Differential test: parcel-geom vs core (JTS) vs PostGIS\n\n");
    JsonNode gen = corpus.results().path("generator");
    md.append("- Fixtures ")
        .append(Corpus.VERSION)
        .append(", `results.json` sha256 `")
        .append(corpus.resultsSha256())
        .append("` (pinned in `")
        .append(Corpus.PINS)
        .append("`), generated by ")
        .append(gen.path("package").asString())
        .append(' ')
        .append(gen.path("version").asString())
        .append(".\n");
    md.append("- PostGIS: `").append(postgisVersion).append("`.\n");
    List<String> disagreements = disagreements(o);
    md.append("- Verdict: **")
        .append(disagreements.isEmpty() ? "all compared cases agree" : "DISAGREEMENT")
        .append("**; allowlist entries: ")
        .append(allowlist.size())
        .append(".\n\n");
    md.append(
        "| File | Cases | Compared | Validity agree | Area agree (n/a) | Split agree (n/a) |"
            + " Disagree | Allowlisted | Skipped |\n");
    md.append("|---|---|---|---|---|---|---|---|---|\n");
    counts(o)
        .forEach((file, c) ->
            md.append(
                "| %s | %d | %d | %d | %d (%d) | %d (%d) | %d | %d | %d |\n"
                    .formatted(
                        file,
                        c.cases(),
                        c.compared(),
                        c.validityAgree(),
                        c.areaAgree(),
                        c.areaNotApplicable(),
                        c.splitAgree(),
                        c.splitNotApplicable(),
                        c.disagree(),
                        c.allowlisted(),
                        c.skipped())));
    md.append("\nTolerances:\n\n");
    md.append("- Area on the millimetre copy: ").append(TOLERANCE_AREA_MM).append(".\n");
    md.append("- Area on metre doubles: ").append(TOLERANCE_AREA_METRES).append(".\n");
    md.append("- ST_Split: ").append(TOLERANCE_ST_SPLIT).append(".\n\n");
    Map<String, Object> st = stats(o.stats());
    md.append("Observed: ");
    List<String> parts = new ArrayList<>();
    st.forEach((k, v) -> parts.add(k + " " + v));
    md.append(String.join(", ", parts)).append(".\n\n");
    if (!disagreements.isEmpty()) {
      md.append("Disagreements:\n\n");
      disagreements.forEach(d -> md.append("- ").append(d).append('\n'));
      md.append('\n');
    }
    if (!allowlist.isEmpty()) {
      md.append("Allowlist:\n\n");
      allowlist.forEach((k, v) ->
          md.append("- `")
              .append(k)
              .append("` (")
              .append(v.problem())
              .append("): ")
              .append(v.reason())
              .append('\n'));
      md.append('\n');
    }
    md.append("Skipped:\n\n");
    Map<String, Integer> skippedPerFile = new TreeMap<>();
    Map<String, String> skippedReason = new TreeMap<>();
    o.skipped()
        .forEach(k -> {
          skippedPerFile.merge(k.file(), 1, Integer::sum);
          skippedReason.put(k.file(), k.reason());
        });
    skippedPerFile.forEach((file, n) ->
        md.append("- ")
            .append(file)
            .append(" (")
            .append(n)
            .append("): ")
            .append(skippedReason.get(file))
            .append(".\n"));
    return md.toString();
  }
}
