package be.kristofs.parcels.canary;

import org.jspecify.annotations.Nullable;

/** Known-bad: NullAway must reject this with [NullAway]. */
final class NullAwayCanary {

  int length(@Nullable String value) {
    return value.length();
  }
}
