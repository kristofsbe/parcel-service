package be.kristofs.parcels.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Checks the layer rules against the production classes of all modules (dirs or jars). */
class ArchitectureTest {

  private static JavaClasses production;

  @BeforeAll
  static void importProductionClasses() {
    production =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("be.kristofs.parcels");
  }

  @Test
  void coreIsPure() {
    LayerRules.CORE_IS_PURE.check(production);
  }

  @Test
  void adaptersDoNotDependOnApp() {
    LayerRules.ADAPTERS_DO_NOT_DEPEND_ON_APP.check(production);
  }

  @Test
  void apiDtosArePlain() {
    LayerRules.API_DTOS_ARE_PLAIN.check(production);
  }

  @Test
  void controllerSignaturesArePlain() {
    LayerRules.CONTROLLER_SIGNATURES_ARE_PLAIN.check(production);
  }
}
