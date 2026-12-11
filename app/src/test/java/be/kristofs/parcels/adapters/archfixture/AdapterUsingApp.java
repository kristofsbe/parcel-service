package be.kristofs.parcels.adapters.archfixture;

import be.kristofs.parcels.app.ParcelServiceApplication;

/**
 * Known-bad fixture for {@code ArchitectureCanaryTest}: a class in an adapters package that depends
 * on app. Lives in test sources only, so the production rule never sees it.
 */
public class AdapterUsingApp {

  public String entryPointName(ParcelServiceApplication application) {
    return application.getClass().getName();
  }
}
