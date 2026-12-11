package dd.trace.instrumentation.springwebflux.gateway;

import static datadog.trace.bootstrap.instrumentation.api.Tags.HTTP_ROUTE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.core.DDSpan;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringBootVersion;

/** The feature is opt-in: by default Gateway requests keep the behavior they had before. */
class GatewayHttpRouteDisabledForkedTest extends AbstractGatewayRouteTest {

  @Test
  void noRouteByDefault() throws Exception {
    DDSpan span = gatewayServerSpan("/api/users/123?page=1");

    assertNull(span.getTag(HTTP_ROUTE));
    assertFalse(span.getResourceName().toString().contains("/api/**"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"a", "and", "b", "async"})
  void composedPredicatesKeepTheDefaultBehavior(String branch) throws Exception {
    DDSpan span = gatewayServerSpan("/branch/x", "X-Branch", branch);

    assertNull(span.getTag(HTTP_ROUTE));
    assertEquals("GET /branch/x", span.getResourceName().toString());
  }

  @Test
  void forwardedCatchAllKeepsItsExistingRoute() throws Exception {
    DDSpan span = gatewayServerSpan("/fwd/anything");

    // Default forwarding tags differ between the pinned Gateway/Boot version pairs.
    if (SpringBootVersion.getVersion().startsWith("2.")) {
      assertNull(span.getTag(HTTP_ROUTE));
      assertEquals("GET /fwd/anything", span.getResourceName().toString());
    } else {
      String route = String.valueOf(span.getTag(HTTP_ROUTE));
      assertTrue(route.startsWith("/** "), route);
      assertEquals("GET " + route, span.getResourceName().toString());
    }
  }
}
