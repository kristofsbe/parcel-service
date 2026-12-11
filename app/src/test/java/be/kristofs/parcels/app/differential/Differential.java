package be.kristofs.parcels.app.differential;

import be.kristofs.parcels.core.geometry.Area;
import be.kristofs.parcels.core.geometry.CanonicalGrid;
import be.kristofs.parcels.core.geometry.GeometryRules;
import be.kristofs.parcels.core.geometry.PolygonValidator;
import be.kristofs.parcels.core.geometry.SetMember;
import be.kristofs.parcels.core.geometry.SplitOutcome;
import be.kristofs.parcels.core.geometry.SplitPlanner;
import be.kristofs.parcels.core.geometry.SplitReason;
import be.kristofs.parcels.core.geometry.Validation;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.operation.polygonize.Polygonizer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Runs every validate, cut, split-plan and neighbour-cut case through three implementations and
 * compares them on validity, area and split: parcel-geom's published {@code results.json} (the
 * client), core (JTS, the server's domain) and PostGIS (the database); accepted splits also against
 * a JTS polygonize oracle on the unsnapped lines. The polyline cases of {@code fixtures/extra}
 * (contract v0.4.0) run the same way, with their hand-worked expected values in place of {@code
 * results.json}. See ADR-012, ADR-017.
 */
final class Differential {

  static final String AGREE = "agree";
  static final String DISAGREE = "disagree";
  static final String ALLOWLISTED = "allowlisted";
  static final String NOT_APPLICABLE = "n/a";

  /** Case files compared here, in report order. */
  static final List<String> COMPARED =
      List.of("validate.json", "cut.json", "split-plan.json", "neighbour-cut.json");

  /** Case files listed as skipped, with the reason. */
  static final Map<String, String> SKIPPED =
      Map.of(
          "divide.json",
          "divide-by-area is not implemented in core (no API endpoint; ADR-004)",
          "roundtrip.json",
          "WGS84 round trip is a projection property, not validity, area or split; covered at the"
              + " API edge (GridProjectionTest)");

  /**
   * PostGIS {@code ST_IsValidReason} texts (prefix before the location) that stand for each fixture
   * reason PostGIS can see. Reasons not listed are parcel rules, checked with their own PostGIS
   * expression ({@link #parcelRuleShown}).
   */
  static final Map<String, Set<String>> REASON_MAP =
      Map.of(
          "self-intersection", Set.of("Self-intersection", "Ring Self-intersection"),
          "duplicate-vertex", Set.of("Ring Self-intersection"),
          "zero-area", Set.of("Self-intersection"));

  /** Fixture reasons PostGIS validity does not have; jtsValid may be true for them. */
  static final Set<String> PARCEL_ONLY =
      Set.of("non-integer-coordinate", "out-of-extent", "too-few-vertices");

  /** Largest snap offset of a computed vertex, sqrt(2)/2 mm ({@code grid.json} snapping). */
  private static final double SNAP = SplitPlanner.MAX_SNAP_OFFSET_MM;

  /** One ulp of a coordinate below 2^20 m, in mm: bound on a metre double's error. */
  private static final double COORD_ULP_MM = Math.ulp(1_048_575.0) * 1000;

  private static final double UNIT_ROUNDOFF = Math.ulp(1.0) / 2;

  private static final double TWO_POW_53 = 0x1p53;

  /** Plain floating factory for the JTS oracle on integer millimetre coordinates. */
  private static final GeometryFactory MM = new GeometryFactory(new PrecisionModel(), 0);

  /** One compared aspect of a case. */
  record Aspect(
      String verdict, String results, String core, String postgis, List<String> problems) {}

  record Row(String file, String id, Aspect validity, Aspect area, Aspect split) {

    List<String> disagreements() {
      List<String> out = new ArrayList<>();
      add(out, "validity", validity);
      add(out, "area", area);
      add(out, "split", split);
      return out;
    }

    private void add(List<String> out, String name, Aspect a) {
      if (a.verdict().equals(DISAGREE)) {
        a.problems().forEach(p -> out.add(file + " " + id + " " + name + ": " + p));
      }
    }
  }

  record Skipped(String file, String id, String reason) {}

  /**
   * A reasoned exception: the aspect counts as allowlisted only if every problem it has starts with
   * {@code problem}; any other problem in the same aspect still disagrees.
   */
  record Allowed(String problem, String reason) {}

  /** Largest observed float deviations against their bounds (for the ADR and the report). */
  static final class Stats {
    double metresAreaMaxErrorMm2;
    double metresAreaMaxRatio;
    double splitMaxDiffMm2;
    double splitMaxRatio;
    int splitCompared;
    int geosMmAreasExact;
    int geosMmAreasBeyond2Pow53;
    int pairsChecked;
    int pairsOverlappingInMetres;
    int polygonizeCompared;
  }

  /**
   * @param fixtureCounts cases per case file in the release
   * @param structural problems with the corpus itself (ids of results.json and fixtures differ)
   */
  record Outcome(
      List<Row> rows,
      List<Skipped> skipped,
      Map<String, Integer> fixtureCounts,
      List<String> structural,
      Stats stats) {}

  private final Postgis pg;
  private final Map<String, Allowed> allowlist;
  private final Stats stats = new Stats();

  /**
   * @param allowlist reasoned exceptions, keyed {@code file/id/aspect}
   */
  Differential(Postgis pg, Map<String, Allowed> allowlist) {
    this.pg = pg;
    this.allowlist = allowlist;
  }

  Outcome run(JsonNode results, Map<String, JsonNode> cases) throws SQLException {
    return run(results, cases, Map.of());
  }

  /**
   * @param extra the service's own case files keyed {@code extra/<file>} ({@link Corpus#extra});
   *     only their polyline cases (a line of more than two positions) are compared
   */
  Outcome run(JsonNode results, Map<String, JsonNode> cases, Map<String, JsonNode> extra)
      throws SQLException {
    List<Row> rows = new ArrayList<>();
    List<Skipped> skipped = new ArrayList<>();
    List<String> structural = new ArrayList<>();
    Map<String, Integer> counts = new TreeMap<>();
    List<String> files = new ArrayList<>(COMPARED);
    files.addAll(new TreeMap<>(SKIPPED).keySet());
    for (String file : files) {
      JsonNode doc = cases.get(file);
      if (doc == null) {
        structural.add(file + " is missing from the release");
        continue;
      }
      String category = doc.path("category").asString();
      Map<String, JsonNode> byId = new LinkedHashMap<>();
      for (JsonNode r : results.path("results").path(category).values()) {
        byId.put(r.path("id").asString(), r);
      }
      List<String> caseIds = new ArrayList<>();
      doc.path("cases").values().forEach(c -> caseIds.add(c.path("id").asString()));
      counts.put(file, caseIds.size());
      if (!caseIds.equals(new ArrayList<>(byId.keySet()))) {
        structural.add(
            "%s: fixture ids %s, results.json %s ids %s"
                .formatted(file, caseIds, category, byId.keySet()));
      }
      for (JsonNode c : doc.path("cases").values()) {
        String id = c.path("id").asString();
        String reason = SKIPPED.get(file);
        if (reason != null) {
          skipped.add(new Skipped(file, id, reason));
          continue;
        }
        JsonNode r = byId.get(id);
        if (r == null) {
          continue; // reported as structural
        }
        rows.add(file.equals("validate.json") ? validate(file, c, r) : split(file, category, c, r));
      }
    }
    for (Map.Entry<String, JsonNode> e : extra.entrySet()) {
      String category = e.getValue().path("category").asString();
      int n = 0;
      for (JsonNode c : e.getValue().path("cases").values()) {
        if (isPolyline(c.path("input"))) {
          n++;
          rows.add(split(e.getKey(), category, c, c.path("expected")));
        }
      }
      counts.put(e.getKey(), n);
    }
    return new Outcome(rows, skipped, counts, structural, stats);
  }

  /** A case with a polyline cut: some line has more than two positions. */
  static boolean isPolyline(JsonNode input) {
    if (input.has("line")) {
      return input.path("line").size() > 2;
    }
    for (JsonNode l : input.path("lines").values()) {
      if (l.size() > 2) {
        return true;
      }
    }
    return false;
  }

  // ---- validate -----------------------------------------------------------------------------

  private Row validate(String file, JsonNode c, JsonNode r) throws SQLException {
    String id = c.path("id").asString();
    List<Pt> ring = points(c.path("input").path("ring"));
    Validation v = PolygonValidator.validateRing(metres(ring));
    boolean coreOk = v instanceof Validation.Valid;
    String coreReason =
        v instanceof Validation.Invalid invalid ? invalid.reasons().get(0).code() : null;
    boolean resOk = r.path("ok").asBoolean();
    String resReason = text(r, "reason");
    boolean jtsValid = c.path("expected").path("jtsValid").asBoolean();
    Postgis.Facts f = pg.facts(pg.store(polygonWkt(ring)));

    Check validity = new Check();
    validity.results = resOk ? "ok" : "refused: " + resReason;
    validity.core = coreOk ? "ok" : "refused: " + coreReason;
    validity.postgis = f.summary() + "; parcel by PostGIS: " + f.parcelOk();
    if (resOk != coreOk || !Objects.equals(resReason, coreReason)) {
      validity.problem("results.json %s, core %s".formatted(validity.results, validity.core));
    }
    if (resOk && v instanceof Validation.Valid valid) {
      List<List<Long>> want = canonical(ringOf(r.path("ring")));
      List<List<Long>> got = closedMm(valid.polygon().polygon());
      if (!want.equals(got)) {
        validity.problem("canonical ring: results.json %s, core %s".formatted(want, got));
      }
    }
    if (f.validMm() != jtsValid) {
      validity.problem(
          "PostGIS ST_IsValid on geom_mm (exact) is %s, fixture jtsValid %s"
              .formatted(f.validMm(), jtsValid));
    }
    if (f.validMetres() != jtsValid) {
      validity.problem(
          "PostGIS ST_IsValid on metre doubles is %s, fixture jtsValid %s"
              .formatted(f.validMetres(), jtsValid));
    }
    if (!resOk && jtsValid && !PARCEL_ONLY.contains(resReason)) {
      validity.problem(
          "jtsValid is true for %s, which is not a parcel-only reason".formatted(resReason));
    }
    if (f.parcelOk() != resOk) {
      validity.problem(
          "PostGIS parcel verdict %s, results.json ok %s".formatted(f.parcelOk(), resOk));
    }
    if (!resOk && resReason != null && !parcelRuleShown(resReason, f)) {
      validity.problem("PostGIS does not show %s: %s".formatted(resReason, f.summary()));
    }

    Check area = new Check();
    if (resOk && v instanceof Validation.Valid valid) {
      area.applicable = true;
      List<List<Long>> ring2 = canonical(ringOf(r.path("ring")));
      compareArea(
          area,
          "ring",
          new BigInteger(r.path("area2Mm2").asString()),
          valid.polygon().twiceAreaMm2(),
          f,
          ring2,
          "results.json");
    }
    return new Row(
        file,
        id,
        validity.toAspect(file, id, "validity", true),
        area.toAspect(file, id, "area", area.applicable),
        new Check().toAspect(file, id, "split", false));
  }

  /** Does PostGIS show the fixture reason (validity reason text or the parcel rule's own test)? */
  private static boolean parcelRuleShown(String reason, Postgis.Facts f) {
    return switch (reason) {
      case "out-of-extent" -> f.constructible() && !f.inExtent();
      case "non-integer-coordinate" ->
          f.constructible() && f.offGridMm() > Postgis.Facts.OFF_GRID_MM;
      case "too-few-vertices" ->
          !f.constructible() || f.emptyMetres() || f.reasonMetres().startsWith("Too few points");
      default -> {
        Set<String> texts = REASON_MAP.get(reason);
        yield texts != null
            && f.constructible()
            && !f.validMm()
            && texts.contains(reasonPrefix(f.reasonMm()));
      }
    };
  }

  static String reasonPrefix(String reason) {
    int bracket = reason.indexOf('[');
    return (bracket < 0 ? reason : reason.substring(0, bracket)).trim();
  }

  // ---- cut, split plan, neighbour cut -------------------------------------------------------

  private Row split(String file, String category, JsonNode c, JsonNode r) throws SQLException {
    String id = c.path("id").asString();
    String source = source(file);
    JsonNode input = c.path("input");
    GeometryRules rules = rules(input);
    List<List<Pt>> lines = new ArrayList<>();
    if (input.has("line")) {
      lines.add(points(input.path("line")));
    } else {
      input.path("lines").values().forEach(l -> lines.add(points(l)));
    }
    List<LineString> jtsLines = new ArrayList<>();
    lines.forEach(l ->
        jtsLines.add(CanonicalGrid.FACTORY.createLineString(metres(l).toArray(Coordinate[]::new))));

    // Inputs: the parent alone, or the parcel set with its target.
    Map<String, List<Pt>> parcels = new LinkedHashMap<>();
    String targetId;
    if (input.has("parcels")) {
      for (JsonNode p : input.path("parcels").values()) {
        parcels.put(p.path("id").asString(), points(p.path("ring")));
      }
      targetId = input.path("targetId").asString();
    } else {
      targetId = "parent";
      parcels.put(targetId, points(input.path("ring")));
    }
    Map<String, Postgis.Stored> stored = new LinkedHashMap<>();
    Map<String, Postgis.Facts> inputFacts = new LinkedHashMap<>();
    for (Map.Entry<String, List<Pt>> e : parcels.entrySet()) {
      Postgis.Stored s = pg.store(polygonWkt(e.getValue()));
      stored.put(e.getKey(), s);
      inputFacts.put(e.getKey(), pg.facts(s));
    }

    SplitOutcome outcome = core(category, input, parcels, targetId, jtsLines, rules);
    // Validity: ok / reason of the three.
    Check validity = new Check();
    boolean resOk = r.path("ok").asBoolean();
    validity.results = describe(r);
    validity.core = describe(outcome);
    if (!validity.results.equals(validity.core)) {
      validity.problem("%s %s, core %s".formatted(source, validity.results, validity.core));
    }
    List<String> pgNotes = new ArrayList<>();
    inputFacts.forEach((pid, f) -> {
      if (!f.parcelOk()) {
        validity.problem("PostGIS: input %s is not a valid parcel: %s".formatted(pid, f.summary()));
      }
    });
    pgNotes.add("inputs valid: " + inputFacts.values().stream().allMatch(Postgis.Facts::parcelOk));
    if (!resOk) {
      String reason = r.path("reason").asString();
      Integer lineIndex = r.has("lineIndex") ? r.path("lineIndex").asInt() : null;
      String lineReason = text(r, "lineReason");
      Optional<Boolean> shown =
          witness(reason, lineIndex, lineReason, stored.get(targetId), lines, stored);
      if (shown.isEmpty()) {
        pgNotes.add(reason + ": parcel rule, no PostGIS counterpart");
      } else {
        pgNotes.add(reason + " shown by PostGIS: " + shown.get());
        if (!shown.get()) {
          validity.problem("PostGIS does not show %s".formatted(reason));
        }
      }
    }
    validity.postgis = String.join("; ", pgNotes);

    Check area = new Check();
    Check split = new Check();
    Postgis.Stored targetRow = stored.get(targetId);
    if (resOk && outcome instanceof SplitOutcome.Split s && targetRow != null) {
      area.applicable = true;
      split.applicable = true;
      List<Pt> target = Objects.requireNonNull(parcels.get(targetId));
      if (r.has("pieces")) {
        compareSplit(r, s, targetRow, target, lines, area, split, "results.json");
      } else {
        compareHandWorked(r, s, targetRow, target, lines, area, split);
      }
    }
    return new Row(
        file,
        id,
        validity.toAspect(file, id, "validity", true),
        area.toAspect(file, id, "area", area.applicable),
        split.toAspect(file, id, "split", split.applicable));
  }

  private static SplitOutcome core(
      String category,
      JsonNode input,
      Map<String, List<Pt>> parcels,
      String targetId,
      List<LineString> lines,
      GeometryRules rules) {
    if (category.equals("neighbour-cut")) {
      List<SetMember> members = new ArrayList<>();
      parcels.forEach((pid, ring) ->
          members.add(
              new SetMember(
                  pid,
                  CanonicalGrid.FACTORY.createPolygon(metres(ring).toArray(Coordinate[]::new)))));
      return SplitPlanner.splitInSet(members, input.path("targetId").asString(), lines, rules);
    }
    Validation v =
        PolygonValidator.validateRing(metres(Objects.requireNonNull(parcels.get(targetId))));
    if (!(v instanceof Validation.Valid valid)) {
      throw new IllegalStateException("fixture parent is not valid: " + v);
    }
    return category.equals("cut")
        ? SplitPlanner.cut(valid.polygon(), lines.get(0), rules)
        : SplitPlanner.plan(valid.polygon(), lines, rules);
  }

  /**
   * The fixture's hand-worked values (piece count, sorted doubled piece areas, parent area,
   * inserted points) against core; then the checks of {@link #compareSplit} on core's rings, each
   * piece with the fixture's area of the same rank.
   */
  private void compareHandWorked(
      JsonNode r,
      SplitOutcome.Split s,
      Postgis.Stored originalStored,
      List<Pt> target,
      List<List<Pt>> lines,
      Check area,
      Check split)
      throws SQLException {
    List<Long> coreAreas = new ArrayList<>();
    s.pieces().forEach(p -> coreAreas.add(p.twiceAreaMm2()));
    List<Long> sortedCore = new ArrayList<>(coreAreas);
    Collections.sort(sortedCore);
    List<Long> want = new ArrayList<>();
    r.path("pieceAreas2Mm2").values().forEach(a -> want.add(Long.parseLong(a.asString())));
    Collections.sort(want);
    if (r.path("pieceCount").asInt() != s.pieces().size() || !want.equals(sortedCore)) {
      split.problem(
          "pieces: fixture %d with doubled areas %s, core %d with %s"
              .formatted(r.path("pieceCount").asInt(), want, s.pieces().size(), sortedCore));
      return;
    }
    List<List<Long>> wantInserted = new ArrayList<>();
    r.path("inserted")
        .values()
        .forEach(p -> wantInserted.add(List.of(p.get(0).longValue(), p.get(1).longValue())));
    List<List<Long>> coreInserted = new ArrayList<>();
    s.inserted()
        .forEach(c ->
            coreInserted.add(
                List.of(
                    Math.round(c.x * CanonicalGrid.SCALE), Math.round(c.y * CanonicalGrid.SCALE))));
    if (!wantInserted.equals(coreInserted)) {
      split.problem("inserted: fixture %s, core %s".formatted(wantInserted, coreInserted));
    }
    // The shape of a results.json entry, from core's rings and the fixture's areas.
    ObjectNode same = Corpus.JSON.createObjectNode();
    ArrayNode pieces = same.putArray("pieces");
    for (int i = 0; i < s.pieces().size(); i++) {
      ObjectNode piece = pieces.addObject();
      ringNode(piece.putArray("ring"), closedMm(s.pieces().get(i).polygon()));
      piece.put("area2Mm2", Long.toString(want.get(sortedCore.indexOf(coreAreas.get(i)))));
    }
    ObjectNode parent = same.putObject("parent");
    ringNode(parent.putArray("ring"), closedMm(s.parent().polygon()));
    parent.put("area2Mm2", r.path("parentArea2Mm2").asString());
    same.putArray("neighbours");
    compareSplit(same, s, originalStored, target, lines, area, split, "fixture");
  }

  private static void ringNode(ArrayNode out, List<List<Long>> ring) {
    ring.forEach(p -> out.addArray().add(p.get(0)).add(p.get(1)));
  }

  private void compareSplit(
      JsonNode r,
      SplitOutcome.Split s,
      Postgis.Stored originalStored,
      List<Pt> target,
      List<List<Pt>> lines,
      Check area,
      Check split,
      String source)
      throws SQLException {
    List<List<List<Long>>> resPieces = new ArrayList<>();
    r.path("pieces").values().forEach(p -> resPieces.add(canonical(ringOf(p.path("ring")))));
    List<List<List<Long>>> corePieces = new ArrayList<>();
    s.pieces().forEach(p -> corePieces.add(closedMm(p.polygon())));
    List<List<Long>> resParent = canonical(ringOf(r.path("parent").path("ring")));
    List<List<Long>> coreParent = closedMm(s.parent().polygon());

    // Rings: results.json vs core, vertex for vertex.
    if (!resPieces.equals(corePieces)) {
      split.problem("piece rings: %s %s, core %s".formatted(source, resPieces, corePieces));
    }
    if (!resParent.equals(coreParent)) {
      split.problem("parent ring: %s %s, core %s".formatted(source, resParent, coreParent));
    }
    Map<String, List<List<Long>>> resNeighbours = new LinkedHashMap<>();
    Map<String, BigInteger> resNeighbourAreas = new LinkedHashMap<>();
    for (JsonNode n : r.path("neighbours").values()) {
      String nid = n.path("id").asString();
      resNeighbours.put(nid, canonical(ringOf(n.path("ring"))));
      resNeighbourAreas.put(nid, new BigInteger(n.path("area2Mm2").asString()));
      SplitOutcome.NeighbourUpdate cn =
          s.neighbours().stream().filter(x -> x.id().equals(nid)).findFirst().orElse(null);
      if (cn == null) {
        split.problem("neighbour %s: in results.json, not in core".formatted(nid));
      } else {
        List<List<Long>> coreRing = canonical(closedMm(cn.polygon()));
        if (!coreRing.equals(resNeighbours.get(nid))) {
          split.problem(
              "neighbour %s ring: results.json %s, core %s"
                  .formatted(nid, resNeighbours.get(nid), coreRing));
        }
        if (cn.changed() != n.path("changed").asBoolean()) {
          split.problem(
              "neighbour %s changed: results.json %s, core %s"
                  .formatted(nid, n.path("changed").asBoolean(), cn.changed()));
        }
      }
    }
    if (resNeighbours.size() != s.neighbours().size()) {
      split.problem(
          "neighbour count: results.json %d, core %d"
              .formatted(resNeighbours.size(), s.neighbours().size()));
    }

    // PostGIS gets parcel-geom's output (results.json rings); core's rings equal them (above).
    List<Postgis.Stored> pieceRows = new ArrayList<>();
    List<Postgis.Facts> pieceFacts = new ArrayList<>();
    for (List<List<Long>> p : resPieces) {
      Postgis.Stored row = pg.store(polygonWktMm(p));
      pieceRows.add(row);
      pieceFacts.add(pg.facts(row));
    }
    Postgis.Stored parentRow = pg.store(polygonWktMm(resParent));
    Postgis.Facts parentFacts = pg.facts(parentRow);
    Map<String, Postgis.Stored> neighbourRows = new LinkedHashMap<>();
    Map<String, Postgis.Facts> neighbourFacts = new LinkedHashMap<>();
    for (Map.Entry<String, List<List<Long>>> e : resNeighbours.entrySet()) {
      Postgis.Stored row = pg.store(polygonWktMm(e.getValue()));
      neighbourRows.put(e.getKey(), row);
      neighbourFacts.put(e.getKey(), pg.facts(row));
    }

    // Area: every piece, the parent and every neighbour, three ways.
    JsonNode resPieceNodes = r.path("pieces");
    List<String> resAreas = new ArrayList<>();
    List<String> coreAreas = new ArrayList<>();
    for (int i = 0; i < resPieces.size(); i++) {
      BigInteger want = new BigInteger(resPieceNodes.get(i).path("area2Mm2").asString());
      long core = i < s.pieces().size() ? s.pieces().get(i).twiceAreaMm2() : -1;
      resAreas.add("piece " + i + " " + want);
      coreAreas.add("piece " + i + " " + core);
      compareArea(area, "piece " + i, want, core, pieceFacts.get(i), resPieces.get(i), source);
    }
    BigInteger resParentArea = new BigInteger(r.path("parent").path("area2Mm2").asString());
    resAreas.add("parent " + resParentArea);
    coreAreas.add("parent " + s.parent().twiceAreaMm2());
    compareArea(
        area, "parent", resParentArea, s.parent().twiceAreaMm2(), parentFacts, resParent, source);
    for (SplitOutcome.NeighbourUpdate cn : s.neighbours()) {
      BigInteger want = resNeighbourAreas.get(cn.id());
      Postgis.Facts f = neighbourFacts.get(cn.id());
      List<List<Long>> ring = resNeighbours.get(cn.id());
      if (want == null || f == null || ring == null) {
        continue; // reported above
      }
      long core = Area.twiceAreaMm2(cn.polygon());
      resAreas.add("neighbour " + cn.id() + " " + want);
      coreAreas.add("neighbour " + cn.id() + " " + core);
      compareArea(area, "neighbour " + cn.id(), want, core, f, ring, source);
    }
    area.results = String.join(", ", resAreas);
    area.core = String.join(", ", coreAreas);

    // Split by PostGIS: validity, disjoint interiors, union, conservation, neighbours.
    List<String> pgNotes = new ArrayList<>();
    for (int i = 0; i < pieceFacts.size(); i++) {
      if (!pieceFacts.get(i).parcelOk()) {
        split.problem(
            "PostGIS: piece %d is not a valid parcel: %s"
                .formatted(i, pieceFacts.get(i).summary()));
      }
    }
    if (!parentFacts.parcelOk()) {
      split.problem("PostGIS: parent is not a valid parcel: %s".formatted(parentFacts.summary()));
    }
    neighbourFacts.forEach((nid, f) -> {
      if (!f.parcelOk()) {
        split.problem(
            "PostGIS: neighbour %s is not a valid parcel: %s".formatted(nid, f.summary()));
      }
    });
    List<Postgis.Stored> all = new ArrayList<>(pieceRows);
    List<String> names = new ArrayList<>();
    for (int i = 0; i < pieceRows.size(); i++) {
      names.add("piece " + i);
    }
    neighbourRows.forEach((nid, row) -> {
      all.add(row);
      names.add("neighbour " + nid);
    });
    int metresOverlaps = 0;
    for (int i = 0; i < all.size(); i++) {
      for (int j = i + 1; j < all.size(); j++) {
        stats.pairsChecked++;
        if (pg.interiorsIntersectMm(all.get(i), all.get(j))) {
          split.problem(
              "PostGIS: interiors of %s and %s intersect (mm)"
                  .formatted(names.get(i), names.get(j)));
        }
        if (pg.interiorsIntersectMetres(all.get(i), all.get(j))) {
          metresOverlaps++;
        }
      }
    }
    stats.pairsOverlappingInMetres += metresOverlaps;
    Postgis.UnionCheck union = pg.union(pieceRows, parentRow);
    if (!union.equals() || union.symDifferenceArea() != 0) {
      split.problem(
          ("PostGIS: union of the pieces is not the parent (ST_Equals %s, symmetric difference %s"
                  + " mm²)")
              .formatted(union.equals(), union.symDifferenceArea()));
    }
    BigInteger sum = BigInteger.ZERO;
    for (Postgis.Facts f : pieceFacts) {
      sum = sum.add(f.area2MmExact() == null ? BigInteger.ZERO : f.area2MmExact());
    }
    if (!sum.equals(parentFacts.area2MmExact())) {
      split.problem(
          "PostGIS: pieces sum to %s doubled mm², parent has %s"
              .formatted(sum, parentFacts.area2MmExact()));
    }
    pgNotes.add(
        "%d pieces valid: %s; interiors disjoint (mm, %d pairs incl. neighbours); union equals"
                .formatted(
                    pieceRows.size(),
                    pieceFacts.stream().allMatch(Postgis.Facts::parcelOk),
                    all.size() * (all.size() - 1) / 2)
            + " parent: %s; sum of pieces %s = parent %s"
                .formatted(union.equals(), sum, parentFacts.area2MmExact()));
    if (!neighbourRows.isEmpty()) {
      pgNotes.add(
          "neighbours valid: "
              + neighbourFacts.values().stream().allMatch(Postgis.Facts::parcelOk));
    }
    if (metresOverlaps > 0) {
      pgNotes.add(metresOverlaps + " pair(s) overlap on metre doubles only (ADR-005)");
    }

    // ST_Split of the original target by the unsnapped lines: count, areas within the snap bound.
    String blade =
        lines.stream()
            .map(l -> l.stream().map(Pt::mm).collect(Collectors.joining(", ", "(", ")")))
            .collect(Collectors.joining(", ", "MULTILINESTRING(", ")"));
    List<Double> pgAreas = pg.splitAreas2(originalStored, blade);
    List<Long> coreSorted = new ArrayList<>();
    s.pieces().forEach(p -> coreSorted.add(p.twiceAreaMm2()));
    Collections.sort(coreSorted);
    int k = s.inserted().size();
    double tol = 0;
    for (List<List<Long>> p : resPieces) {
      tol = Math.max(tol, splitTolerance(p, k));
    }
    stats.splitCompared++;
    if (pgAreas.size() != coreSorted.size()) {
      split.problem(
          "ST_Split gives %d pieces, core %d (areas %s vs %s)"
              .formatted(pgAreas.size(), coreSorted.size(), pgAreas, coreSorted));
    } else {
      double worst = 0;
      for (int i = 0; i < pgAreas.size(); i++) {
        double diff = Math.abs(pgAreas.get(i) - coreSorted.get(i));
        worst = Math.max(worst, diff);
        stats.splitMaxDiffMm2 = Math.max(stats.splitMaxDiffMm2, diff);
        if (tol > 0) {
          stats.splitMaxRatio = Math.max(stats.splitMaxRatio, diff / tol);
        }
      }
      if (worst > tol) {
        split.problem(
            "ST_Split areas %s differ from core %s by %s doubled mm², bound %s"
                .formatted(pgAreas, coreSorted, worst, tol));
      }
      pgNotes.add(
          "ST_Split: %d pieces, max area difference %s doubled mm² (bound %s, %d inserted points)"
              .formatted(pgAreas.size(), fmt(worst), fmt(tol), k));
    }
    // JTS polygonize of the original target's boundary noded with the unsnapped lines.
    List<Double> jtsAreas = polygonizeAreas2(target, lines);
    if (jtsAreas.size() != coreSorted.size()) {
      split.problem(
          "JTS polygonize gives %d faces, core %d pieces (areas %s vs %s)"
              .formatted(jtsAreas.size(), coreSorted.size(), jtsAreas, coreSorted));
    } else {
      double worst = 0;
      for (int i = 0; i < jtsAreas.size(); i++) {
        worst = Math.max(worst, Math.abs(jtsAreas.get(i) - coreSorted.get(i)));
      }
      stats.polygonizeCompared++;
      if (worst > tol) {
        split.problem(
            "JTS polygonize areas %s differ from core %s by %s doubled mm², bound %s"
                .formatted(jtsAreas, coreSorted, worst, tol));
      }
      pgNotes.add(
          "JTS polygonize: %d faces, max area difference %s doubled mm²"
              .formatted(jtsAreas.size(), fmt(worst)));
    }
    split.results = resPieces.size() + " pieces, " + resNeighbours.size() + " neighbours";
    split.core =
        s.pieces().size()
            + " pieces, "
            + s.neighbours().size()
            + (source.equals("results.json")
                ? " neighbours; rings equal results.json: "
                    + (resPieces.equals(corePieces) && resParent.equals(coreParent))
                : " neighbours; PostGIS checks core's rings (the fixture has counts and areas)");
    split.postgis = String.join("; ", pgNotes);
  }

  // ---- area ---------------------------------------------------------------------------------

  private void compareArea(
      Check check,
      String label,
      BigInteger results,
      long core,
      Postgis.Facts f,
      List<List<Long>> closedRing,
      String source) {
    if (!results.equals(BigInteger.valueOf(core))) {
      check.problem("%s: %s %s, core %s".formatted(label, source, results, core));
    }
    BigInteger exact = f.area2MmExact();
    if (!results.equals(exact)) {
      check.problem(
          "%s: PostGIS exact (numeric, geom_mm) %s, %s %s"
              .formatted(label, exact, source, results));
    }
    double geosTol = geosMmTolerance(closedRing);
    double geosErr =
        new BigDecimal(f.area2MmGeos()).subtract(new BigDecimal(results)).abs().doubleValue();
    if (geosTol == 0) {
      stats.geosMmAreasExact++;
    } else {
      stats.geosMmAreasBeyond2Pow53++;
    }
    if (geosErr > geosTol) {
      check.problem(
          "%s: PostGIS ST_Area(geom_mm) * 2 = %s, %s %s (allowed %s)"
              .formatted(
                  label,
                  new BigDecimal(f.area2MmGeos()).toPlainString(),
                  source,
                  results,
                  geosTol));
    }
    double metresTol = metresTolerance(closedRing);
    double metresErr = Math.abs(f.area2Metres() - results.doubleValue());
    stats.metresAreaMaxErrorMm2 = Math.max(stats.metresAreaMaxErrorMm2, metresErr);
    stats.metresAreaMaxRatio = Math.max(stats.metresAreaMaxRatio, metresErr / metresTol);
    if (metresErr > metresTol) {
      check.problem(
          "%s: PostGIS ST_Area(geom) * 2e6 = %s, %s %s, off by %s (bound %s)"
              .formatted(label, f.area2Metres(), source, results, metresErr, metresTol));
    }
    String note =
        "%s exact %s, ST_Area(geom_mm)*2 %s%s, metres off by %s (bound %s)"
            .formatted(
                label,
                exact,
                new BigDecimal(f.area2MmGeos()).toPlainString(),
                geosTol == 0 ? " (exact: partial sums < 2^53)" : " (bound " + fmt(geosTol) + ")",
                fmt(metresErr),
                fmt(metresTol));
    check.postgis = check.postgis.isEmpty() ? note : check.postgis + "; " + note;
    if (check.results.isEmpty()) {
      check.results = results.toString();
      check.core = Long.toString(core);
    }
  }

  /**
   * PostGIS's shoelace ({@code ptarray_signed_area}) sums {@code (x_i - x_0) * (y_{i-1} - y_{i+1})}
   * in doubles. On integers it is exact when every partial sum stays below 2^53, which {@code S =
   * sum |x_i - x_0| * |y_{i-1} - y_{i+1}| < 2^53} guarantees: bound 0. Otherwise each of the n
   * products and n additions rounds by at most half an ulp of S.
   */
  static double geosMmTolerance(List<List<Long>> closed) {
    double s = shoelaceMagnitude(closed);
    int n = closed.size();
    return s < TWO_POW_53 ? 0 : 2.0 * n * Math.ulp(s);
  }

  /**
   * Bound on {@code |ST_Area(geom) * 2e6 - exact|} for a ring stored as metre doubles: every
   * coordinate is off by at most one ulp below 2^20 m (eps), so each term {@code x * dy} moves by
   * at most {@code 2 eps (|x| + |dy|)}, summing to {@code 2 eps (n W + 2 P)} (W width, P perimeter,
   * in mm); the double arithmetic adds {@code n u S}. Doubled for safety.
   */
  static double metresTolerance(List<List<Long>> closed) {
    int n = closed.size();
    long minX = Long.MAX_VALUE;
    long maxX = Long.MIN_VALUE;
    for (List<Long> p : closed) {
      minX = Math.min(minX, p.get(0));
      maxX = Math.max(maxX, p.get(0));
    }
    double width = maxX - minX;
    return 4 * COORD_ULP_MM * (n * width + 2 * perimeter(closed))
        + 4 * n * UNIT_ROUNDOFF * shoelaceMagnitude(closed);
  }

  /**
   * Bound on the doubled-area difference between a snapped piece and the unsnapped piece of {@code
   * ST_Split}: moving one vertex by d changes the doubled area by {@code |d x (next - prev)| <= |d|
   * P / 2} (prev and next lie on the closed boundary of perimeter P). With k inserted points, each
   * moved at most sqrt(2)/2 mm, the bound is {@code k sqrt(2)/2 (P + 2k) / 2}; the doubles of
   * {@code ST_Split} add the float bound of {@link #metresTolerance}.
   */
  static double splitTolerance(List<List<Long>> closed, int k) {
    return k * SNAP * (perimeter(closed) + 2.0 * k) / 2 + metresTolerance(closed);
  }

  private static double shoelaceMagnitude(List<List<Long>> closed) {
    double s = 0;
    long x0 = closed.get(0).get(0);
    for (int i = 1; i + 1 < closed.size(); i++) {
      s +=
          Math.abs((double) (closed.get(i).get(0) - x0))
              * Math.abs((double) (closed.get(i - 1).get(1) - closed.get(i + 1).get(1)));
    }
    return s;
  }

  private static double perimeter(List<List<Long>> closed) {
    double p = 0;
    for (int i = 0; i + 1 < closed.size(); i++) {
      p +=
          Math.hypot(
              (double) (closed.get(i + 1).get(0) - closed.get(i).get(0)),
              (double) (closed.get(i + 1).get(1) - closed.get(i).get(1)));
    }
    return p;
  }

  // ---- PostGIS witnesses for refusals --------------------------------------------------------

  /**
   * Whether PostGIS shows the geometric condition a refusal reason names, on the millimetre copies.
   * Empty for parcel rules without a PostGIS counterpart (snapping, minimum area, ids, empty plan).
   */
  private Optional<Boolean> witness(
      String reason,
      @Nullable Integer lineIndex,
      @Nullable String lineReason,
      Postgis.@Nullable Stored target,
      List<List<Pt>> lines,
      Map<String, Postgis.Stored> parcels)
      throws SQLException {
    if (reason.equals("plan-line-invalid")) {
      if (lineIndex == null || lineReason == null || target == null) {
        return Optional.of(false);
      }
      return lineWitness(lineReason, target, lines.get(lineIndex));
    }
    if (reason.equals("plan-duplicate-line")) {
      if (lineIndex == null || target == null) {
        return Optional.of(false);
      }
      for (int j = 0; j < lineIndex; j++) {
        if (pg.chordsOverlap(target, lineWkt(lines.get(j)), lineWkt(lines.get(lineIndex)))) {
          return Optional.of(true);
        }
      }
      return Optional.of(false);
    }
    if (reason.equals("set-overlap")) {
      List<Postgis.Stored> rows = new ArrayList<>(parcels.values());
      for (int i = 0; i < rows.size(); i++) {
        for (int j = i + 1; j < rows.size(); j++) {
          if (pg.interiorsIntersectMm(rows.get(i), rows.get(j))) {
            return Optional.of(true);
          }
        }
      }
      return Optional.of(false);
    }
    if (target == null || lines.size() != 1) {
      return Optional.empty();
    }
    return lineWitness(reason, target, lines.get(0));
  }

  private Optional<Boolean> lineWitness(String reason, Postgis.Stored target, List<Pt> line)
      throws SQLException {
    @Nullable String expression =
        switch (reason) {
          case "out-of-extent" -> "NOT ST_CoveredBy(l, extent)";
          case "cut-degenerate-line" ->
              "EXISTS (SELECT 1 FROM generate_series(1, ST_NumPoints(l) - 1) i"
                  + " WHERE ST_Equals(ST_PointN(l, i), ST_PointN(l, i + 1)))";
          case "cut-self-intersects" -> "NOT ST_IsSimple(l) OR ST_IsClosed(l)";
          case "cut-endpoint-inside" ->
              "ST_Contains(t, ST_StartPoint(l)) OR ST_Contains(t, ST_EndPoint(l))";
          case "cut-along-edge" -> "ST_Relate(l, ST_Boundary(t), '1********')";
          case "cut-misses-parcel" -> "NOT ST_Relate(l, t, 'T********')";
          case "cut-more-than-two-pieces" -> "ST_NumGeometries(ST_Split(t, l)) > 2";
          case "cut-reenters-parcel" -> "ST_NumGeometries(ST_Split(t, l)) > 2";
          case "cut-point-count" -> "ST_NumPoints(l) < 2 OR ST_NumPoints(l) > 64";
          default -> null;
        };
    if (expression == null) {
      return Optional.empty();
    }
    return Optional.of(pg.lineWitness(target, lineWkt(line), expression));
  }

  // ---- describing outcomes ------------------------------------------------------------------

  private static String describe(JsonNode r) {
    if (r.path("ok").asBoolean()) {
      int n = r.has("pieceCount") ? r.path("pieceCount").asInt() : r.path("pieces").size();
      return "ok, " + n + " pieces";
    }
    StringBuilder sb = new StringBuilder("refused: ").append(r.path("reason").asString());
    if (r.has("lineIndex")) {
      sb.append(" (line ").append(r.path("lineIndex").asInt());
      if (r.has("lineReason")) {
        sb.append(": ").append(r.path("lineReason").asString());
      }
      sb.append(')');
    }
    return sb.toString();
  }

  private static String describe(SplitOutcome outcome) {
    if (outcome instanceof SplitOutcome.Split s) {
      return "ok, " + s.pieces().size() + " pieces";
    }
    SplitReason reason = ((SplitOutcome.Rejected) outcome).reason();
    StringBuilder sb = new StringBuilder("refused: ").append(reason.code());
    if (reason.lineIndex() != null) {
      sb.append(" (line ").append(reason.lineIndex());
      if (reason.lineReason() != null) {
        sb.append(": ").append(reason.lineReason());
      }
      sb.append(')');
    }
    return sb.toString();
  }

  // ---- aspects ------------------------------------------------------------------------------

  /** Collects one aspect's three sides and its problems. */
  private final class Check {
    boolean applicable;
    String results = "";
    String core = "";
    String postgis = "";
    final List<String> problems = new ArrayList<>();

    void problem(String message) {
      problems.add(message);
    }

    Aspect toAspect(String file, String id, String aspect, boolean isApplicable) {
      String key = file + "/" + id + "/" + aspect;
      String verdict;
      if (!problems.isEmpty()) {
        Allowed allowed = allowlist.get(key);
        verdict =
            allowed != null && problems.stream().allMatch(p -> p.startsWith(allowed.problem()))
                ? ALLOWLISTED
                : DISAGREE;
      } else {
        verdict = isApplicable ? AGREE : NOT_APPLICABLE;
      }
      return new Aspect(verdict, results, core, postgis, List.copyOf(problems));
    }
  }

  // ---- geometry helpers ---------------------------------------------------------------------

  /** A fixture point: exact decimal millimetres (a few fixtures are deliberately off-grid). */
  record Pt(BigDecimal x, BigDecimal y) {
    String metres() {
      return x.movePointLeft(3).toPlainString() + " " + y.movePointLeft(3).toPlainString();
    }

    String mm() {
      return x.toPlainString() + " " + y.toPlainString();
    }

    Coordinate coordinate() {
      return new Coordinate(x.movePointLeft(3).doubleValue(), y.movePointLeft(3).doubleValue());
    }
  }

  static List<Pt> points(JsonNode ring) {
    List<Pt> out = new ArrayList<>();
    for (JsonNode p : ring.values()) {
      out.add(new Pt(p.get(0).decimalValue(), p.get(1).decimalValue()));
    }
    return out;
  }

  private static List<Coordinate> metres(List<Pt> ring) {
    List<Coordinate> out = new ArrayList<>();
    ring.forEach(p -> out.add(p.coordinate()));
    return out;
  }

  /** Polygon WKT in metres; an open ring is closed (core accepts open or closed rings). */
  static String polygonWkt(List<Pt> ring) {
    if (ring.isEmpty()) {
      return "POLYGON EMPTY";
    }
    List<Pt> closed = new ArrayList<>(ring);
    if (!closed.get(0).equals(closed.get(closed.size() - 1))) {
      closed.add(closed.get(0));
    }
    return closed.stream().map(Pt::metres).collect(Collectors.joining(", ", "POLYGON((", "))"));
  }

  /** Polygon WKT in metres from a closed integer-millimetre ring. */
  static String polygonWktMm(List<List<Long>> closed) {
    return closed.stream()
        .map(p ->
            BigDecimal.valueOf(p.get(0), 3).toPlainString()
                + " "
                + BigDecimal.valueOf(p.get(1), 3).toPlainString())
        .collect(Collectors.joining(", ", "POLYGON((", "))"));
  }

  private static String lineWkt(List<Pt> line) {
    return line.stream().map(Pt::mm).collect(Collectors.joining(", ", "LINESTRING(", ")"));
  }

  private static List<List<Long>> ringOf(JsonNode ring) {
    List<List<Long>> out = new ArrayList<>();
    for (JsonNode p : ring.values()) {
      out.add(List.of(p.get(0).longValue(), p.get(1).longValue()));
    }
    return out;
  }

  private static List<List<Long>> closedMm(Polygon p) {
    List<List<Long>> out = new ArrayList<>();
    for (Coordinate c : p.getExteriorRing().getCoordinates()) {
      out.add(
          List.of(Math.round(c.x * CanonicalGrid.SCALE), Math.round(c.y * CanonicalGrid.SCALE)));
    }
    return out;
  }

  /** Closed ring in canonical form: counter-clockwise, from the smallest vertex (x, then y). */
  static List<List<Long>> canonical(List<List<Long>> closed) {
    List<List<Long>> open = new ArrayList<>(closed.subList(0, closed.size() - 1));
    BigInteger twice = BigInteger.ZERO;
    for (int i = 0; i < open.size(); i++) {
      List<Long> a = open.get(i);
      List<Long> b = open.get((i + 1) % open.size());
      twice =
          twice.add(
              BigInteger.valueOf(a.get(0))
                  .multiply(BigInteger.valueOf(b.get(1)))
                  .subtract(BigInteger.valueOf(b.get(0)).multiply(BigInteger.valueOf(a.get(1)))));
    }
    if (twice.signum() < 0) {
      Collections.reverse(open);
    }
    int start = 0;
    for (int i = 1; i < open.size(); i++) {
      List<Long> p = open.get(i);
      List<Long> best = open.get(start);
      if (p.get(0) < best.get(0) || (p.get(0).equals(best.get(0)) && p.get(1) < best.get(1))) {
        start = i;
      }
    }
    List<List<Long>> out = new ArrayList<>();
    for (int i = 0; i < open.size(); i++) {
      out.add(open.get((start + i) % open.size()));
    }
    out.add(out.get(0));
    return out;
  }

  private static GeometryRules rules(JsonNode input) {
    if (!input.has("minAreaMm2")) {
      return GeometryRules.DEFAULT;
    }
    return new GeometryRules(
        input.path("minAreaMm2").decimalValue().movePointLeft(6).doubleValue(), 1000);
  }

  /** Where the expected values come from: parcel-geom's results.json or a hand-worked fixture. */
  private static String source(String file) {
    return file.startsWith("extra/") ? "fixture" : "results.json";
  }

  /**
   * JTS oracle: doubled areas (mm², ascending) of the faces inside the target of its boundary noded
   * with the unsnapped lines, polygonized in millimetres (integer doubles, exact predicates).
   */
  static List<Double> polygonizeAreas2(List<Pt> target, List<List<Pt>> lines) {
    Polygon t = MM.createPolygon(mmCoordinates(closed(target)));
    Geometry noded = t.getExteriorRing();
    for (List<Pt> l : lines) {
      noded = noded.union(MM.createLineString(mmCoordinates(l)));
    }
    Polygonizer polygonizer = new Polygonizer();
    polygonizer.add(noded);
    Geometry faces = polygonizer.getGeometry();
    List<Double> out = new ArrayList<>();
    for (int i = 0; i < faces.getNumGeometries(); i++) {
      Geometry face = faces.getGeometryN(i);
      if (t.contains(face.getInteriorPoint())) {
        out.add(2 * face.getArea());
      }
    }
    Collections.sort(out);
    return out;
  }

  private static List<Pt> closed(List<Pt> ring) {
    List<Pt> out = new ArrayList<>(ring);
    if (!out.get(0).equals(out.get(out.size() - 1))) {
      out.add(out.get(0));
    }
    return out;
  }

  private static Coordinate[] mmCoordinates(List<Pt> points) {
    return points.stream()
        .map(p -> new Coordinate(p.x().doubleValue(), p.y().doubleValue()))
        .toArray(Coordinate[]::new);
  }

  private static @Nullable String text(JsonNode node, String field) {
    return node.has(field) ? node.path(field).asString() : null;
  }

  static String fmt(double v) {
    return v == 0 ? "0" : String.format(java.util.Locale.ROOT, "%.3g", v);
  }
}
