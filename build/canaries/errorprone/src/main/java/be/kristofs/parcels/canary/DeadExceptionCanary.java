package be.kristofs.parcels.canary;

/** Known-bad: Error Prone must reject this with [DeadException]. */
final class DeadExceptionCanary {

  void check(int value) {
    if (value < 0) {
      new IllegalArgumentException("negative");
    }
  }
}
