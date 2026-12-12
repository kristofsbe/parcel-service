package be.kristofs.parcels.app.api;

import be.kristofs.parcels.adapters.persistence.ParcelStore;
import be.kristofs.parcels.adapters.persistence.StoredParcel;
import be.kristofs.parcels.app.api.RequestReader.ParcelInput;
import be.kristofs.parcels.app.api.dto.Dtos;
import be.kristofs.parcels.app.service.ParcelSplitService;
import be.kristofs.parcels.app.service.ParcelWriteService;
import be.kristofs.parcels.app.service.WriteOutcome;
import be.kristofs.parcels.core.geometry.GeometryRules;
import be.kristofs.parcels.core.geometry.ValidPolygon;
import be.kristofs.parcels.core.parcel.ParcelStatus;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Parcels of a dataset. Order of checks per request: query parameters and {@code If-Match} (400,
 * 428), the path (404), the body's JSON shape (400), the geometry (422), then the write under the
 * dataset lock (404, 409, 412, 422 overlap). Every write outcome is mapped by an exhaustive {@code
 * switch} over its sealed type.
 */
@RestController
@RequestMapping("/datasets/{datasetId}/parcels")
class ParcelController {

  private final ParcelWriteService writes;
  private final ParcelSplitService splits;
  private final ParcelStore parcels;
  private final GeometryRules rules;

  ParcelController(
      ParcelWriteService writes,
      ParcelSplitService splits,
      ParcelStore parcels,
      GeometryRules rules) {
    this.writes = writes;
    this.splits = splits;
    this.parcels = parcels;
    this.rules = rules;
  }

  @GetMapping
  ResponseEntity<Dtos.ParcelCollection> list(
      @PathVariable String datasetId,
      @RequestParam(required = false) @Nullable String crs,
      @RequestParam(required = false) @Nullable String status) {
    GeoMapper geo = new GeoMapper(Crs.of(crs));
    boolean all;
    if (status == null || status.equals("active")) {
      all = false;
    } else if (status.equals("all")) {
      all = true;
    } else {
      throw ApiProblem.badRequest("unknown status '" + status + "'; use active or all");
    }
    UUID dataset = existingDataset(datasetId);
    List<StoredParcel> found = all ? parcels.findAll(dataset) : parcels.findActive(dataset);
    // The full listing already contains every child in id order. Use the same snapshot for
    // lineage instead of issuing a separate query for every retired parent.
    Map<UUID, List<UUID>> children = new HashMap<>();
    if (all) {
      for (StoredParcel p : found) {
        UUID parent = p.parentId();
        if (parent != null) {
          children.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(p.id());
        }
      }
    }
    List<Dtos.Parcel> features =
        found.stream().map(p -> geo.parcel(p, children.getOrDefault(p.id(), List.of()))).toList();
    return ResponseEntity.ok()
        .contentType(Http.GEO_JSON)
        .header(Http.CONTENT_CRS, Crs.of(crs).contentCrs())
        .body(new Dtos.ParcelCollection(features));
  }

  @PostMapping(consumes = {Http.GEO_JSON_VALUE, MediaType.APPLICATION_JSON_VALUE})
  ResponseEntity<Dtos.Parcel> create(
      @PathVariable String datasetId,
      @RequestParam(required = false) @Nullable String crs,
      @RequestBody byte[] body) {
    Crs requestCrs = Crs.of(crs);
    UUID dataset = existingDataset(datasetId);
    ParcelInput input = RequestReader.parcel(body);
    GeoMapper geo = new GeoMapper(requestCrs);
    ValidPolygon shape = geo.polygon(input.rings(), rules);
    return switch (writes.create(
        dataset, shape.polygon(), input.name(), input.description(), input.declaredAreaM2())) {
      case WriteOutcome.Saved saved ->
          parcelResponse(HttpStatus.CREATED, saved.parcel(), requestCrs)
              .location(URI.create(location(saved.parcel())))
              .body(geo.parcel(saved.parcel(), List.of()));
      case WriteOutcome.Overlap overlap ->
          throw ApiProblem.overlap(geo.conflicts(overlap.conflicts()));
      case WriteOutcome.NotFound notFound -> throw datasetNotFound(datasetId);
    };
  }

  @GetMapping("/{parcelId}")
  ResponseEntity<Dtos.Parcel> get(
      @PathVariable String datasetId,
      @PathVariable String parcelId,
      @RequestParam(required = false) @Nullable String crs) {
    Crs requestCrs = Crs.of(crs);
    StoredParcel p = existingParcel(datasetId, parcelId);
    return parcelResponse(HttpStatus.OK, p, requestCrs)
        .body(new GeoMapper(requestCrs).parcel(p, childIds(p)));
  }

  @PutMapping(
      path = "/{parcelId}",
      consumes = {Http.GEO_JSON_VALUE, MediaType.APPLICATION_JSON_VALUE})
  ResponseEntity<Dtos.Parcel> replace(
      @PathVariable String datasetId,
      @PathVariable String parcelId,
      @RequestParam(required = false) @Nullable String crs,
      @RequestBody byte[] body,
      HttpServletRequest request) {
    Crs requestCrs = Crs.of(crs);
    long expected = Http.ifMatch(request);
    StoredParcel current = existingParcel(datasetId, parcelId);
    ParcelInput input = RequestReader.parcel(body);
    GeoMapper geo = new GeoMapper(requestCrs);
    ValidPolygon shape = geo.polygon(input.rings(), rules);
    return switch (writes.replace(
        current.datasetId(),
        current.id(),
        expected,
        shape.polygon(),
        input.name(),
        input.description(),
        input.declaredAreaM2())) {
      case WriteOutcome.Saved saved ->
          parcelResponse(HttpStatus.OK, saved.parcel(), requestCrs)
              .body(geo.parcel(saved.parcel(), List.of()));
      case WriteOutcome.Overlap overlap ->
          throw ApiProblem.overlap(geo.conflicts(overlap.conflicts()));
      case WriteOutcome.Stale stale -> throw ApiProblem.stale(stale.currentVersion());
      case WriteOutcome.NotFound notFound -> throw parcelNotFound(parcelId);
      case WriteOutcome.Retired retired -> throw retired(parcelId);
    };
  }

  @DeleteMapping("/{parcelId}")
  ResponseEntity<Void> delete(
      @PathVariable String datasetId, @PathVariable String parcelId, HttpServletRequest request) {
    long expected = Http.ifMatch(request);
    UUID dataset = Http.id(datasetId, "dataset");
    UUID parcel = Http.id(parcelId, "parcel");
    return switch (writes.delete(dataset, parcel, expected)) {
      case WriteOutcome.Deleted deleted -> ResponseEntity.noContent().build();
      case WriteOutcome.Stale stale -> throw ApiProblem.stale(stale.currentVersion());
      case WriteOutcome.NotFound notFound -> throw parcelNotFound(parcelId);
      case WriteOutcome.Retired retired -> throw retired(parcelId);
      case WriteOutcome.HasChildren children ->
          throw ApiProblem.of(
              ProblemType.HAS_CHILDREN,
              "parcel "
                  + parcelId
                  + " was split into "
                  + children.childIds()
                  + "; it stays for lineage");
      case WriteOutcome.HasParent parent ->
          throw ApiProblem.of(
              ProblemType.HAS_PARENT,
              "parcel "
                  + parcelId
                  + " is a piece of "
                  + parent.parentId()
                  + "; it stays for lineage");
    };
  }

  @PostMapping(path = "/{parcelId}/split", consumes = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<Dtos.SplitResult> split(
      @PathVariable String datasetId,
      @PathVariable String parcelId,
      @RequestParam(required = false) @Nullable String crs,
      @RequestBody byte[] body,
      HttpServletRequest request) {
    Crs requestCrs = Crs.of(crs);
    long expected = Http.ifMatch(request);
    UUID dataset = Http.id(datasetId, "dataset");
    UUID parcel = Http.id(parcelId, "parcel");
    RequestReader.SplitPlanInput plan = RequestReader.splitPlan(body);
    GeoMapper geo = new GeoMapper(requestCrs);
    return switch (splits.split(dataset, parcel, expected, geo.lines(plan.lines()), rules)) {
      case WriteOutcome.SplitApplied applied -> {
        List<UUID> childIds =
            applied.pieces().stream()
                .map(StoredParcel::id)
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
        Dtos.SplitResult result =
            new Dtos.SplitResult(
                geo.parcel(applied.parent(), childIds),
                applied.pieces().stream().map(p -> geo.parcel(p, List.of())).toList(),
                applied.updatedNeighbours().stream().map(p -> geo.parcel(p, List.of())).toList());
        yield ResponseEntity.status(HttpStatus.CREATED)
            .contentType(MediaType.APPLICATION_JSON)
            .header(Http.CONTENT_CRS, requestCrs.contentCrs())
            .body(result);
      }
      case WriteOutcome.SplitRefused refused ->
          throw ApiProblem.invalidSplit(GeoMapper.splitReasons(refused.reasons()));
      case WriteOutcome.Overlap overlap ->
          throw ApiProblem.overlap(geo.conflicts(overlap.conflicts()));
      case WriteOutcome.Stale stale -> throw ApiProblem.stale(stale.currentVersion());
      case WriteOutcome.NotFound notFound -> throw parcelNotFound(parcelId);
      case WriteOutcome.Retired retired -> throw retired(parcelId);
    };
  }

  private static ResponseEntity.BodyBuilder parcelResponse(
      HttpStatus status, StoredParcel p, Crs crs) {
    return ResponseEntity.status(status)
        .contentType(Http.GEO_JSON)
        .header(HttpHeaders.ETAG, Http.etag(p.version()))
        .header(Http.CONTENT_CRS, crs.contentCrs());
  }

  private static String location(StoredParcel p) {
    return "/datasets/" + p.datasetId() + "/parcels/" + p.id();
  }

  /** Children exist only for retired parcels (a split retires its parent). */
  private List<UUID> childIds(StoredParcel p) {
    return p.status() == ParcelStatus.RETIRED ? parcels.childIds(p.id()) : List.of();
  }

  private UUID existingDataset(String datasetId) {
    UUID id = Http.id(datasetId, "dataset");
    if (!parcels.datasetExists(id)) {
      throw datasetNotFound(datasetId);
    }
    return id;
  }

  private StoredParcel existingParcel(String datasetId, String parcelId) {
    UUID dataset = Http.id(datasetId, "dataset");
    UUID parcel = Http.id(parcelId, "parcel");
    return parcels.find(dataset, parcel).orElseThrow(() -> parcelNotFound(parcelId));
  }

  private static ApiProblem datasetNotFound(String datasetId) {
    return ApiProblem.notFound("no dataset with id '" + datasetId + "'");
  }

  private static ApiProblem parcelNotFound(String parcelId) {
    return ApiProblem.notFound("no parcel with id '" + parcelId + "' in this dataset");
  }

  private static ApiProblem retired(String parcelId) {
    return ApiProblem.of(
        ProblemType.RETIRED, "parcel " + parcelId + " was retired by a split and cannot change");
  }
}
