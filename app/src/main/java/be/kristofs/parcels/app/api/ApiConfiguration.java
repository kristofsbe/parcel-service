package be.kristofs.parcels.app.api;

import be.kristofs.parcels.core.geometry.GeometryRules;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Geometry rules and browser access.
 *
 * <ul>
 *   <li>{@code parcel-service.rules.min-area-m2} (default 1) and {@code
 *       parcel-service.rules.max-vertices} (default 1000).
 *   <li>{@code parcel-service.cors.allowed-origins}: comma-separated origins (default the
 *       parcel-editor dev server {@code http://localhost:5173}). Preflight allows {@code
 *       Content-Type} and {@code If-Match}; responses expose {@code ETag}, {@code Location} and
 *       {@code Content-Crs}.
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
class ApiConfiguration implements WebMvcConfigurer {

  private final List<String> allowedOrigins;

  ApiConfiguration(
      @Value("${parcel-service.cors.allowed-origins:http://localhost:5173}")
          List<String> allowedOrigins) {
    this.allowedOrigins = List.copyOf(allowedOrigins);
  }

  @Bean
  GeometryRules geometryRules(
      @Value("${parcel-service.rules.min-area-m2:1}") double minAreaM2,
      @Value("${parcel-service.rules.max-vertices:1000}") int maxVertices) {
    return new GeometryRules(minAreaM2, maxVertices);
  }

  @Override
  public void addCorsMappings(CorsRegistry registry) {
    registry
        .addMapping("/**")
        .allowedOrigins(allowedOrigins.toArray(String[]::new))
        .allowedMethods("GET", "POST", "PUT", "DELETE")
        .allowedHeaders(HttpHeaders.CONTENT_TYPE, HttpHeaders.IF_MATCH)
        .exposedHeaders(HttpHeaders.ETAG, HttpHeaders.LOCATION, Http.CONTENT_CRS);
  }
}
