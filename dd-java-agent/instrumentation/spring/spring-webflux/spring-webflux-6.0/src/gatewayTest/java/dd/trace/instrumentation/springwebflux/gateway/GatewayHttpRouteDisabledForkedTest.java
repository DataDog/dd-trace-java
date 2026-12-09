package dd.trace.instrumentation.springwebflux.gateway;

import static datadog.trace.bootstrap.instrumentation.api.Tags.HTTP_ROUTE;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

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
}
