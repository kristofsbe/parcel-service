package be.kristofs.parcels.app.api;

import be.kristofs.parcels.adapters.persistence.DatasetStore;
import be.kristofs.parcels.adapters.persistence.StoredDataset;
import be.kristofs.parcels.app.api.dto.Dtos;
import be.kristofs.parcels.core.geometry.CanonicalGrid;
import be.kristofs.parcels.core.geometry.GeometryRules;
import java.math.BigDecimal;
import java.net.URI;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** {@code /rules} and {@code /datasets}. */
@RestController
class DatasetController {

  /** The shared fixtures release whose rules core follows (vendored under {@code fixtures/}). */
  static final String FIXTURES_VERSION = "0.1.2";

  private final DatasetStore datasets;
  private final GeometryRules rules;

  DatasetController(DatasetStore datasets, GeometryRules rules) {
    this.datasets = datasets;
    this.rules = rules;
  }

  @GetMapping("/rules")
  ResponseEntity<Dtos.Rules> rules() {
    Dtos.Rules body =
        new Dtos.Rules(
            FIXTURES_VERSION,
            new Dtos.Extent(
                GeoMapper.plain(BigDecimal.valueOf(CanonicalGrid.MIN_X_MM, 3)),
                GeoMapper.plain(BigDecimal.valueOf(CanonicalGrid.MIN_Y_MM, 3)),
                GeoMapper.plain(BigDecimal.valueOf(CanonicalGrid.MAX_X_MM, 3)),
                GeoMapper.plain(BigDecimal.valueOf(CanonicalGrid.MAX_Y_MM, 3))),
            new Dtos.Grid("EPSG:" + CanonicalGrid.SRID, new BigDecimal("0.001")),
            "EPSG:" + CanonicalGrid.SRID,
            BigDecimal.valueOf(rules.minAreaM2()),
            rules.maxVertices());
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
  }

  @PostMapping(path = "/datasets", consumes = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<Dtos.Dataset> create(@RequestBody byte[] body) {
    StoredDataset created = datasets.create(RequestReader.dataset(body).name());
    return ResponseEntity.created(URI.create("/datasets/" + created.id()))
        .contentType(MediaType.APPLICATION_JSON)
        .body(dto(created));
  }

  @GetMapping("/datasets/{datasetId}")
  ResponseEntity<Dtos.Dataset> get(@PathVariable String datasetId) {
    StoredDataset found =
        datasets
            .find(Http.id(datasetId, "dataset"))
            .orElseThrow(() -> ApiProblem.notFound("no dataset with id '" + datasetId + "'"));
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(dto(found));
  }

  private static Dtos.Dataset dto(StoredDataset d) {
    return new Dtos.Dataset(d.id(), d.name(), d.createdAt().toString());
  }
}
