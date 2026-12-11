package be.kristofs.parcels.app.service;

import java.util.Objects;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Shared by the service ITs so they run in one cached Spring context: PostGIS in Docker (digest
 * pinned in the root pom) and the race gate.
 */
@TestConfiguration(proxyBeanMethods = false)
class ServiceTestConfig {

  @Bean
  @ServiceConnection
  PostgreSQLContainer postgis() {
    String image =
        Objects.requireNonNull(
            System.getProperty("postgis.image"),
            "system property postgis.image is not set; run the ITs through Maven (failsafe)");
    return new PostgreSQLContainer(
        DockerImageName.parse(image).asCompatibleSubstituteFor("postgres"));
  }

  @Bean
  static RaceGate raceGate() {
    return new RaceGate();
  }
}
