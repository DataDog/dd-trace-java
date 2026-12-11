package datadog.trace.instrumentation.springwebflux.server;

import static datadog.trace.instrumentation.springwebflux.server.GatewayRoute.MATCHED_PATH_ATTR;
import static datadog.trace.instrumentation.springwebflux.server.GatewayRoute.MATCHED_PATH_ROUTE_ID_ATTR;
import static datadog.trace.instrumentation.springwebflux.server.GatewayRoute.ROUTE_ATTR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class GatewayRouteTest {

  /** Stands in for {@code org.springframework.cloud.gateway.route.Route}. */
  public static class FakeRoute {
    private final String id;

    FakeRoute(String id) {
      this.id = id;
    }

    public String getId() {
      return id;
    }
  }

  /** A route type without a {@code getId()} method. */
  public static class RouteWithoutId {}

  @Test
  void attributeNamesMatchSpringCloudGateway() {
    // ServerWebExchangeUtils.qualify(name) is ServerWebExchangeUtils.class.getName() + "." + name
    String prefix = "org.springframework.cloud.gateway.support.ServerWebExchangeUtils.";
    assertEquals(prefix + "gatewayRoute", ROUTE_ATTR);
    assertEquals(prefix + "gatewayPredicateMatchedPathAttr", MATCHED_PATH_ATTR);
    assertEquals(prefix + "gatewayPredicateMatchedPathRouteIdAttr", MATCHED_PATH_ROUTE_ID_ATTR);
  }

  @Test
  void matchedPathOfTheSelectedRoute() {
    assertEquals(
        "/api/**", GatewayRoute.resolve(new FakeRoute("api-service"), "/api/**", "api-service"));
  }

  @Test
  void patternIsReturnedAsWrittenInThePredicate() {
    // the pattern, not the concrete request path
    assertEquals("/api/{*rest}", GatewayRoute.resolve(new FakeRoute("r1"), "/api/{*rest}", "r1"));
  }

  @Test
  void matchedPathLeftByAnotherCandidateRouteIsIgnored() {
    // route "first" matched /api/** but a later predicate failed; "second" was selected
    assertNull(GatewayRoute.resolve(new FakeRoute("second"), "/api/**", "first"));
  }

  @Test
  void noRouteSelected() {
    assertNull(GatewayRoute.resolve(null, "/api/**", "api-service"));
  }

  @Test
  void noMatchedPath() {
    assertNull(GatewayRoute.resolve(new FakeRoute("api-service"), null, "api-service"));
  }

  @Test
  void noMatchedPathRouteId() {
    assertNull(GatewayRoute.resolve(new FakeRoute("api-service"), "/api/**", null));
  }

  @Test
  void notAGatewayRequest() {
    assertNull(GatewayRoute.resolve(null, null, null));
  }

  @Test
  void emptyMatchedPath() {
    assertNull(GatewayRoute.resolve(new FakeRoute("r1"), "", "r1"));
  }

  @Test
  void routeWithNullId() {
    assertNull(GatewayRoute.resolve(new FakeRoute(null), "/api/**", "r1"));
  }

  @Test
  void routeWithoutGetId() {
    assertNull(GatewayRoute.resolve(new RouteWithoutId(), "/api/**", "r1"));
  }

  @Test
  void unexpectedAttributeTypes() {
    assertNull(GatewayRoute.resolve(new FakeRoute("r1"), 42, "r1"));
    assertNull(GatewayRoute.resolve(new FakeRoute("r1"), "/api/**", 42));
  }
}
