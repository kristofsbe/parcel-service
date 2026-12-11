package be.kristofs.parcels.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaType;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.springframework.web.bind.annotation.RestController;

/** Layer rules, shared by the real check and its canary. */
final class LayerRules {

  /** Core stays pure: no framework, persistence, JSON or outer-layer types. */
  static final ArchRule CORE_IS_PURE =
      noClasses()
          .that()
          .resideInAPackage("be.kristofs.parcels.core..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage(
              "org.springframework..",
              "org.hibernate..",
              "jakarta.persistence..",
              "jakarta.transaction..",
              "tools.jackson..",
              "com.fasterxml.jackson..",
              "java.sql..",
              "javax.sql..",
              "be.kristofs.parcels.adapters..",
              "be.kristofs.parcels.app..")
          .because("core is pure domain; I/O and frameworks live in adapters and app");

  /** Adapters never reach into the entry point. */
  static final ArchRule ADAPTERS_DO_NOT_DEPEND_ON_APP =
      noClasses()
          .that()
          .resideInAPackage("be.kristofs.parcels.adapters..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("be.kristofs.parcels.app..")
          .because("dependencies point inward: app -> adapters -> core");

  /** Geometry and persistence types that must not reach the REST API. */
  private static final String[] INTERNAL = {
    "org.locationtech.jts..", "jakarta.persistence..", "org.hibernate.."
  };

  /** Response DTOs are JSON shapes: no JTS, no JPA, no persistence records. */
  static final ArchRule API_DTOS_ARE_PLAIN =
      noClasses()
          .that()
          .resideInAPackage("be.kristofs.parcels.app.api.dto..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage(
              "org.locationtech.jts..",
              "jakarta.persistence..",
              "org.hibernate..",
              "be.kristofs.parcels.adapters..")
          .because("JTS geometries and JPA entities never reach the API (plan, ADR-010)");

  /** Controller handler methods take and return no JTS or JPA types (generic arguments too). */
  static final ArchRule CONTROLLER_SIGNATURES_ARE_PLAIN =
      methods()
          .that()
          .areDeclaredInClassesThat()
          .areAnnotatedWith(RestController.class)
          .should(useNoInternalTypesInTheirSignature())
          .because("JTS geometries and JPA entities never reach the API (plan, ADR-010)");

  private static ArchCondition<JavaMethod> useNoInternalTypesInTheirSignature() {
    return new ArchCondition<>("use no JTS or JPA types in their signature") {
      @Override
      public void check(JavaMethod method, ConditionEvents events) {
        List<JavaType> types = new ArrayList<>(method.getParameterTypes());
        types.add(method.getReturnType());
        for (JavaType type : types) {
          for (JavaClass raw : type.getAllInvolvedRawTypes()) {
            boolean internal =
                Arrays.stream(INTERNAL)
                        .anyMatch(
                            p -> (raw.getPackageName() + ".").startsWith(p.replace("..", ".")))
                    || raw.isAnnotatedWith("jakarta.persistence.Entity");
            if (internal) {
              events.add(
                  SimpleConditionEvent.violated(
                      method, method.getFullName() + " uses " + raw.getName()));
            }
          }
        }
      }
    };
  }

  private LayerRules() {}
}
