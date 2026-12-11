package be.kristofs.parcels.app.service;

import static be.kristofs.parcels.app.service.Db.rect;
import static org.assertj.core.api.Assertions.assertThat;

import be.kristofs.parcels.adapters.persistence.StoredParcel;
import be.kristofs.parcels.core.parcel.ParcelStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Polygon;

/** Which active parcels take part in a split: envelope meets the parent's, grown by 1 mm. */
class NeighbourCandidatesTest {

  private static StoredParcel parcel(String name, Polygon geom) {
    return new StoredParcel(
        UUID.randomUUID(),
        UUID.randomUUID(),
        name,
        null,
        null,
        geom,
        1,
        ParcelStatus.ACTIVE,
        null,
        Instant.EPOCH,
        Instant.EPOCH);
  }

  @Test
  void touchingAndNearbyParcelsAreCandidatesFarOnesAreNot() {
    StoredParcel parent = parcel("parent", rect(0, 0, 100, 100));
    StoredParcel sharedEdge = parcel("shared edge", rect(100, 0, 200, 100));
    StoredParcel corner = parcel("corner", rect(100, 100, 200, 200));
    StoredParcel withinOneMm = parcel("1 mm away", rect(100.001, 0, 200, 100));
    StoredParcel twoMmAway = parcel("2 mm away", rect(100.002, 0, 200, 100));
    StoredParcel far = parcel("far", rect(500, 500, 600, 600));

    List<StoredParcel> candidates =
        ParcelSplitService.neighbourCandidates(
            parent, List.of(parent, sharedEdge, corner, withinOneMm, twoMmAway, far));

    assertThat(candidates).containsExactly(sharedEdge, corner, withinOneMm);
  }
}
