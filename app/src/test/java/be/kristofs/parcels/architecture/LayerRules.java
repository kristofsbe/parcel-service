package be.kristofs.parcels.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.lang.ArchRule;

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

  private LayerRules() {}
}
