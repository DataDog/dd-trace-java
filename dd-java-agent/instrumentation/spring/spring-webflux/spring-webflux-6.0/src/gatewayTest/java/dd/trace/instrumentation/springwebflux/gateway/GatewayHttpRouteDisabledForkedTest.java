package dd.trace.instrumentation.springwebflux.gateway;

import static datadog.trace.bootstrap.instrumentation.api.Tags.HTTP_ROUTE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.core.DDSpan;
import org.junit.jupiter.api.Test;

/** The feature is opt-in: by default Gateway requests keep the behavior they had before. */
class GatewayHttpRouteDisabledForkedTest extends AbstractGatewayRouteTest {

  @Test
  void noRouteByDefault() throws Exception {
    DDSpan span = gatewayServerSpan("/api/users/123?page=1");

    assertNull(span.getTag(HTTP_ROUTE));
    assertFalse(span.getResourceName().toString().contains("/api/**"));
  }

  @Test
  void forwardedCatchAllKeepsItsExistingRoute() throws Exception {
    DDSpan span = gatewayServerSpan("/fwd/anything");

    String route = String.valueOf(span.getTag(HTTP_ROUTE));
    assertTrue(route.startsWith("/** "));
    assertEquals("GET " + route, span.getResourceName().toString());
  }
}
