package be.kristofs.parcels.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import be.kristofs.parcels.core.archfixture.CoreClassUsingSpring;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.EvaluationResult;
import org.junit.jupiter.api.Test;

/** Proves the layer rules are not vacuous: a known-bad core class must be reported. */
class ArchitectureCanaryTest {

  @Test
  void coreRuleReportsSpringDependency() {
    JavaClasses bad = new ClassFileImporter().importClasses(CoreClassUsingSpring.class);

    EvaluationResult result = LayerRules.CORE_IS_PURE.evaluate(bad);

    assertThat(result.hasViolation()).isTrue();
    assertThat(result.getFailureReport().getDetails())
        .anySatisfy(line -> assertThat(line).contains("org.springframework"));
  }
}
