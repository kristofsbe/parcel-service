package be.kristofs.parcels.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** The whole application starts against PostGIS, with the Flyway schema applied. */
@SpringBootTest
@Import(ApplicationContextIT.Postgis.class)
class ApplicationContextIT {

  @Autowired ApplicationContext context;
  @Autowired JdbcTemplate jdbc;

  @Test
  void contextStartsWithMigratedSchema() {
    assertThat(context.getBean(ParcelServiceApplication.class)).isNotNull();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success",
                Integer.class))
        .isEqualTo(1);
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class Postgis {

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
}
