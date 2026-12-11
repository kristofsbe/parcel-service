package be.kristofs.parcels.core.canary;

class QualifiedStaticCall {
  void check(Object o) {
    org.springframework.util.Assert.notNull(o, "o");
  }
}
