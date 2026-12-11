package dd.trace.instrumentation.springwebflux.gateway;

import static java.util.Collections.singletonList;
import static org.springframework.cloud.gateway.handler.AsyncPredicate.from;
import static org.springframework.cloud.gateway.route.Route.async;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.web.reactive.function.server.RequestPredicates.GET;
import static org.springframework.web.reactive.function.server.RequestPredicates.all;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.util.function.Predicate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.cloud.gateway.filter.OrderedGatewayFilter;
import org.springframework.cloud.gateway.handler.predicate.HeaderRoutePredicateFactory;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;

/** Applications used by the Spring Cloud Gateway {@code http.route} tests. */
final class GatewayTestApplications {

  static final String BACKEND_METHOD_HEADER = "X-Backend-Method";

  private GatewayTestApplications() {}

  /** The service that the gateway forwards to. Gateway auto-configuration is switched off. */
  @Configuration
  @EnableAutoConfiguration
  static class Backend {
    @Bean
    RouterFunction<ServerResponse> everything() {
      return route(
          all(),
          request ->
              ServerResponse.ok()
                  .header(BACKEND_METHOD_HEADER, request.method().name())
                  .bodyValue("backend"));
    }
  }

  /** Gateway fixtures with configured and Java routes, a controller, and a forward target. */
  @Configuration
  @EnableAutoConfiguration
  static class Gateway {
    @Bean
    RouteLocator composedRoutes(@Value("${gateway.test.backend-uri}") String backendUri) {
      Predicate<ServerWebExchange> path = pathPredicate("/branch/**");
      Predicate<ServerWebExchange> headerA = header("a");
      Predicate<ServerWebExchange> headerB = header("b");
      Predicate<ServerWebExchange> nested = header("nested");
      Predicate<ServerWebExchange> negated = header("negated");
      Predicate<ServerWebExchange> custom = path.and(headerA).or(header("custom"));
      Predicate<ServerWebExchange> shared = path;
      for (int i = 0; i < 7; i++) {
        shared = shared.and(shared);
      }
      Predicate<ServerWebExchange> large = header("large").and(shared);
      return () ->
          Flux.just(
              async()
                  .id("sync-branches")
                  .uri(backendUri)
                  .predicate(path.and(headerA).or(headerB))
                  .build(),
              async()
                  .id("async-branches")
                  .uri(backendUri)
                  .asyncPredicate(from(path).and(from(headerA)).or(from(header("async"))))
                  .build(),
              async()
                  .id("nested-branches")
                  .uri(backendUri)
                  .predicate(path.and(headerA).or(nested).and(nested))
                  .build(),
              async()
                  .id("negated-branch")
                  .uri(backendUri)
                  .predicate(path.and(headerA).negate().and(negated))
                  .build(),
              async()
                  .id("async-negated-branch")
                  .uri(backendUri)
                  .asyncPredicate(
                      from(path).and(from(headerA)).negate().and(from(header("async-negated"))))
                  .build(),
              async().id("custom-branches").uri(backendUri).predicate(custom::test).build(),
              async().id("large-conjunction").uri(backendUri).predicate(large).build(),
              async()
                  .id("async-conjunction")
                  .uri(backendUri)
                  .asyncPredicate(from(path).and(from(header("and"))))
                  .build(),
              async()
                  .id("ambiguous-forward")
                  .uri("forward:/internal/ambiguous")
                  .predicate(path.and(headerA).or(header("forward")).and(path))
                  .build(),
              async()
                  .id("method-forward")
                  .uri("forward:/internal/method")
                  .predicate(pathPredicate("/method/**"))
                  .filter(
                      new OrderedGatewayFilter(
                          (exchange, chain) ->
                              chain.filter(
                                  exchange
                                      .mutate()
                                      .request(request -> request.method(POST))
                                      .build()),
                          -1))
                  .build());
    }

    private static Predicate<ServerWebExchange> pathPredicate(String pattern) {
      return new PathRoutePredicateFactory()
          .apply(new PathRoutePredicateFactory.Config().setPatterns(singletonList(pattern)));
    }

    private static Predicate<ServerWebExchange> header(String branch) {
      return new HeaderRoutePredicateFactory()
          .apply(new HeaderRoutePredicateFactory.Config().setHeader("X-Branch").setRegexp(branch));
    }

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
