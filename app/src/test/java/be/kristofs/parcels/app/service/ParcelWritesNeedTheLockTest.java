package be.kristofs.parcels.app.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Modifier;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Outside the persistence package, parcel rows can only be written through {@code ParcelStore},
 * which needs a {@code LockedDataset}. A public Spring Data repository or entity would let app code
 * save a parcel without the dataset lock (ADR-005).
 */
class ParcelWritesNeedTheLockTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "be.kristofs.parcels.adapters.persistence.ParcelRepository",
        "be.kristofs.parcels.adapters.persistence.ParcelEntity"
      })
  void lockFreeParcelWritersAreNotPublic(String className) throws ClassNotFoundException {
    assertThat(Modifier.isPublic(Class.forName(className).getModifiers()))
        .as(className + " is public")
        .isFalse();
  }
}
