package be.kristofs.parcels.core.archfixture;

import org.springframework.stereotype.Component;

/**
 * Known-bad fixture for {@code ArchitectureCanaryTest}: a class in a core package that depends on
 * Spring. Lives in test sources only, so the production rule never sees it.
 */
@Component
public class CoreClassUsingSpring {}
