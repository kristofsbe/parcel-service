package be.kristofs.parcels.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import be.kristofs.parcels.adapters.archfixture.AdapterUsingApp;
import be.kristofs.parcels.app.api.dto.archfixture.DtoWithGeometry;
import be.kristofs.parcels.app.archfixture.ControllerReturningJts;
import be.kristofs.parcels.core.archfixture.CoreClassUsingSpring;
import be.kristofs.parcels.core.archfixture.CoreClassUsingSpringByName;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.EvaluationResult;
import org.junit.jupiter.api.Test;

/** Proves the layer rules are not vacuous: each known-bad fixture must be reported. */
class ArchitectureCanaryTest {

  @Test
  void coreRuleReportsSpringDependency() {
    JavaClasses bad = new ClassFileImporter().importClasses(CoreClassUsingSpring.class);

    EvaluationResult result = LayerRules.CORE_IS_PURE.evaluate(bad);

    assertThat(result.hasViolation()).isTrue();
    assertThat(result.getFailureReport().getDetails())
        .anySatisfy(line -> assertThat(line).contains("org.springframework"));
  }

  @Test
  void coreRuleReportsFullyQualifiedSpringUseWithoutImport() {
    JavaClasses bad = new ClassFileImporter().importClasses(CoreClassUsingSpringByName.class);

    EvaluationResult result = LayerRules.CORE_IS_PURE.evaluate(bad);

    assertThat(result.hasViolation()).isTrue();
    assertThat(result.getFailureReport().getDetails())
        .anySatisfy(line -> assertThat(line).contains("org.springframework.util.StopWatch"));
  }

  @Test
  void dtoRuleReportsJtsField() {
    JavaClasses bad = new ClassFileImporter().importClasses(DtoWithGeometry.class);

    EvaluationResult result = LayerRules.API_DTOS_ARE_PLAIN.evaluate(bad);

    assertThat(result.hasViolation()).isTrue();
    assertThat(result.getFailureReport().getDetails())
        .anySatisfy(line -> assertThat(line).contains("org.locationtech.jts.geom.Polygon"));
  }

  @Test
  void controllerRuleReportsJtsInAGenericReturnType() {
    JavaClasses bad = new ClassFileImporter().importClasses(ControllerReturningJts.class);

    EvaluationResult result = LayerRules.CONTROLLER_SIGNATURES_ARE_PLAIN.evaluate(bad);

    assertThat(result.hasViolation()).isTrue();
    assertThat(result.getFailureReport().getDetails())
        .anySatisfy(line -> assertThat(line).contains("uses org.locationtech.jts.geom.Polygon"));
  }

  @Test
  void adaptersRuleReportsAppDependency() {
    JavaClasses bad = new ClassFileImporter().importClasses(AdapterUsingApp.class);

    EvaluationResult result = LayerRules.ADAPTERS_DO_NOT_DEPEND_ON_APP.evaluate(bad);

    assertThat(result.hasViolation()).isTrue();
    assertThat(result.getFailureReport().getDetails())
        .anySatisfy(line -> assertThat(line).contains("be.kristofs.parcels.app"));
  }
}
