package dd.trace.instrumentation.springwebflux.gateway;

import static datadog.trace.api.config.TraceInstrumentationConfig.HTTP_SERVER_ROUTE_BASED_NAMING;
import static datadog.trace.api.config.TraceInstrumentationConfig.SPRING_CLOUD_GATEWAY_HTTP_ROUTE_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.Tags.HTTP_ROUTE;
import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import org.tabletest.junit.TableTest;

/** Gateway route tags preserve URL-based resource names when route-based naming is disabled. */
@WithConfig(key = SPRING_CLOUD_GATEWAY_HTTP_ROUTE_ENABLED, value = "true")
@WithConfig(key = HTTP_SERVER_ROUTE_BASED_NAMING, value = "false")
class GatewayHttpRouteNamingDisabledForkedTest extends AbstractGatewayRouteTest {

  @TableTest({
    "Scenario       | path                    | route      | resource                ",
    "strip prefix   | /api/users/alice?page=1 | /api/**    | GET /api/users/alice    ",
    "forward        | /public/orders/alice    | /public/** | GET /public/orders/alice",
    "method rewrite | /method/orders/alice    | /method/** | GET /method/orders/alice"
  })
  void routeTagDoesNotRenameTheIngressResource(String path, String route, String resource)
      throws Exception {
    DDSpan span = gatewayServerSpan(path);

    assertEquals(route, String.valueOf(span.getTag(HTTP_ROUTE)));
    assertEquals(resource, span.getResourceName().toString());
  }
}
