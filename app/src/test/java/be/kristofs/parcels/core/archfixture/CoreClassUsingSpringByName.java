package be.kristofs.parcels.core.archfixture;

/**
 * Known-bad fixture for {@code ArchitectureCanaryTest}: a core class that uses Spring through a
 * fully qualified name, without an import. Lives in test sources only.
 */
public class CoreClassUsingSpringByName {

  public long elapsedNanos() {
    org.springframework.util.StopWatch watch = new org.springframework.util.StopWatch();
    return watch.getTotalTimeNanos();
  }
}
