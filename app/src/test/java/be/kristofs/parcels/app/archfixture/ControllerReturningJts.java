package be.kristofs.parcels.app.archfixture;

import java.util.List;
import org.locationtech.jts.geom.Polygon;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/**
 * Known-bad fixture for {@code ArchitectureCanaryTest}: a controller whose handler returns a JTS
 * type inside a generic response. Lives in test sources only, so the production rule never sees it.
 */
@RestController
public class ControllerReturningJts {

  public ResponseEntity<List<Polygon>> shapes() {
    return ResponseEntity.ok(List.of());
  }
}
