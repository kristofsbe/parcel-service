package be.kristofs.parcels.app.api;

import be.kristofs.parcels.adapters.persistence.OverlapConflict;
import be.kristofs.parcels.adapters.persistence.OverlapQuery;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.aopalliance.intercept.MethodInterceptor;
import org.jspecify.annotations.Nullable;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.PrecisionModel;
import org.springframework.aop.framework.Advised;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** PostGIS in Docker for the API tests, and a test-only way to fake one database conflict. */
@TestConfiguration(proxyBeanMethods = false)
class ApiTestConfig {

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
  static ConflictInjector conflictInjector() {
    return new ConflictInjector();
  }

  /**
   * Advice in front of the real {@link OverlapQuery} proxy: once armed, the next {@code conflicts}
   * call returns one made-up conflict with the given parcel instead of querying. Lets a test reach
   * the split's final database check, which core's own checks make unreachable with real data, and
   * see that everything written before it rolls back.
   */
  static final class ConflictInjector implements BeanPostProcessor {

    private static final GeometryFactory FLOATING = new GeometryFactory(new PrecisionModel(), 3812);

    private final AtomicReference<@Nullable UUID> next = new AtomicReference<>();

    void armOnce(UUID conflictWith) {
      next.set(conflictWith);
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
      if (bean instanceof OverlapQuery) {
        if (!(bean instanceof Advised advised) || advised.isFrozen()) {
          throw new IllegalStateException(beanName + " is not an open AOP proxy");
        }
        advised.addAdvice(
            0,
            (MethodInterceptor)
                invocation -> {
                  UUID with = next.getAndSet(null);
                  if (with != null && invocation.getMethod().getName().equals("conflicts")) {
                    return List.of(
                        new OverlapConflict(
                            with,
                            FLOATING.createPolygon(
                                new Coordinate[] {
                                  new Coordinate(650000, 670000),
                                  new Coordinate(650001, 670000),
                                  new Coordinate(650001, 670001),
                                  new Coordinate(650000, 670000)
                                }),
                            0.5));
                  }
                  return invocation.proceed();
                });
      }
      return bean;
    }
  }
}
