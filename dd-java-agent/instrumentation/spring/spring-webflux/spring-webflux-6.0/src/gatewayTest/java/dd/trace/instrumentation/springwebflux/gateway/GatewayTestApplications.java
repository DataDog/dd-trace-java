package dd.trace.instrumentation.springwebflux.gateway;

import static org.springframework.web.reactive.function.server.RequestPredicates.GET;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

/** Applications used by the Spring Cloud Gateway {@code http.route} tests. */
final class GatewayTestApplications {

  private GatewayTestApplications() {}

  /** The service that the gateway forwards to. Gateway auto-configuration is switched off. */
  @Configuration
  @EnableAutoConfiguration
  static class Backend {
    @Bean
    RouterFunction<ServerResponse> everything() {
      return route(GET("/**"), request -> ServerResponse.ok().bodyValue("backend"));
    }
  }

  /**
   * The gateway. Its routes are set by the test through {@code spring.cloud.gateway.routes}. It
   * also serves an annotated controller, which does not go through Gateway at all, and a catch-all
   * functional route that a {@code forward:} route can target.
   */
  @Configuration
  @EnableAutoConfiguration
  static class Gateway {
    @Bean
    LocalController localController() {
      return new LocalController();
    }

    /**
     * A functional route whose pattern is the catch-all {@code /**}, which is not used as a route.
     * Functional routes are ordered before Gateway, so it only matches the forwarded path.
     */
    @Bean
    RouterFunction<ServerResponse> catchAll() {
      return route(
          GET("/**").and(request -> request.path().equals("/forwarded-target")),
          request -> ServerResponse.ok().bodyValue("catch-all"));
    }
  }

  @RestController
  static class LocalController {
    @GetMapping("/local/{id}")
    String local(@PathVariable("id") String id) {
      return "local " + id;
    }
  }
}
