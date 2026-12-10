package be.kristofs.parcels.adapters.persistence;

import java.util.Objects;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** PostgreSQL + PostGIS in Docker; the image digest is pinned in the root pom. */
@TestConfiguration(proxyBeanMethods = false)
class PostgisContainerConfig {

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
}
