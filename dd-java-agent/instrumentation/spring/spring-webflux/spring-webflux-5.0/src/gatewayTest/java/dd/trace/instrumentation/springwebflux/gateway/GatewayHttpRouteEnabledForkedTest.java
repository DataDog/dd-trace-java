package dd.trace.instrumentation.springwebflux.gateway;

import static datadog.trace.bootstrap.instrumentation.api.Tags.HTTP_ROUTE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.config.TraceInstrumentationConfig;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;

/** With {@code DD_TRACE_SPRING_CLOUD_GATEWAY_HTTP_ROUTE_ENABLED=true}. */
@WithConfig(
    key = TraceInstrumentationConfig.SPRING_CLOUD_GATEWAY_HTTP_ROUTE_ENABLED,
    value = "true")
class GatewayHttpRouteEnabledForkedTest extends AbstractGatewayRouteTest {

  @Test
  void pathPredicateIsTheRouteDespiteQueryAndStripPrefix() throws Exception {
    DDSpan span = gatewayServerSpan("/api/users/123?page=1");

    assertEquals("/api/**", String.valueOf(span.getTag(HTTP_ROUTE)));
    assertEquals("GET /api/**", span.getResourceName().toString());
  }

  @ParameterizedTest
  @ValueSource(strings = {"/api/users/1", "/api/users/2?x=y", "/api/orders/9/items"})
  void concretePathsShareOneRoute(String path) throws Exception {
    assertEquals("/api/**", String.valueOf(gatewayServerSpan(path).getTag(HTTP_ROUTE)));
  }

  @Test
  void routeWhoseLaterPredicatesMatchedKeepsItsPath() throws Exception {
    DDSpan span = gatewayServerSpan("/tenant/x", "X-Tenant", "a");

    assertEquals("/tenant/**", String.valueOf(span.getTag(HTTP_ROUTE)));
    assertEquals("GET /tenant/**", span.getResourceName().toString());
  }

  @Test
  void pathLeftByAnEarlierCandidateRouteIsNotUsed() throws Exception {
    // tenant-a wrote /tenant/** and then rejected the request on its header, tenant-b was selected
    DDSpan span = gatewayServerSpan("/tenant/x", "X-Tenant", "b");

    assertNull(span.getTag(HTTP_ROUTE));
  }

  @ParameterizedTest
  @ValueSource(strings = {"b", "async", "nested", "negated", "async-negated", "custom"})
  void pathLeftByARejectedBranchOfTheSelectedRouteIsNotUsed(String branch) throws Exception {
    DDSpan span = gatewayServerSpan("/branch/x", "X-Branch", branch);

    assertNull(span.getTag(HTTP_ROUTE));
    assertEquals("GET /branch/x", span.getResourceName().toString());
  }

  @Test
  void largePredicateGraphUsesFallback() throws Exception {
    DDSpan span = gatewayServerSpan("/branch/x", "X-Branch", "large");

    assertNull(span.getTag(HTTP_ROUTE));
    assertEquals("GET /branch/x", span.getResourceName().toString());
  }

  @Test
  void asyncConjunctionKeepsItsMatchedPath() throws Exception {
    DDSpan span = gatewayServerSpan("/branch/x", "X-Branch", "and");

    assertEquals("/branch/**", String.valueOf(span.getTag(HTTP_ROUTE)));
    assertEquals("GET /branch/**", span.getResourceName().toString());
  }

  @Test
  void disjunctionUsesFallbackEvenWhenThePathBranchMatches() throws Exception {
    DDSpan span = gatewayServerSpan("/branch/x", "X-Branch", "a");

    assertNull(span.getTag(HTTP_ROUTE));
    assertFalse(span.getResourceName().toString().contains("/branch/**"));
  }

  @Test
  void catchAllPatternFallsBackToTheGatewayPath() throws Exception {
    // the forwarded request is handled by a GET /** functional route, whose pattern is not a route
    DDSpan span = gatewayServerSpan("/fwd/anything");

    assertEquals("/fwd/**", String.valueOf(span.getTag(HTTP_ROUTE)));
    assertEquals("GET /fwd/**", span.getResourceName().toString());
  }

  @TableTest({
    "Scenario           | path              | route      | backendMethod",
    "Gateway redispatch | /public/orders/42 | /public/** | GET          ",
    "method rewrite     | /method/orders/42 | /method/** | POST         "
  })
  void gatewayForwardKeepsIngressRouteAndMethod(String path, String route, String backendMethod)
      throws Exception {
    DDSpan span = gatewayServerSpanWithBackendMethod(path, backendMethod);

    assertEquals(route, String.valueOf(span.getTag(HTTP_ROUTE)));
    assertEquals("GET " + route, span.getResourceName().toString());
  }

  @TableTest({
    "Scenario    | path            | header         | value  ",
    "header-only | /header-forward | X-Forward-Only | true   ",
    "ambiguous   | /branch/x       | X-Branch       | forward"
  })
  void gatewayForwardDoesNotEnrichAnIneligibleIngress(String path, String header, String value)
      throws Exception {
    DDSpan span = gatewayServerSpan(path, header, value);

    assertNull(span.getTag(HTTP_ROUTE));
    assertEquals("GET " + path, span.getResourceName().toString());
  }

  @Test
  void nonGatewayCatchAllKeepsItsExistingRoute() throws Exception {
    DDSpan span = gatewayServerSpan("/forwarded-target");

    String route = String.valueOf(span.getTag(HTTP_ROUTE));
    assertTrue(route.startsWith("/** "));
    assertEquals("GET " + route, span.getResourceName().toString());
  }

  @Test
  void annotatedControllerKeepsPrecedence() throws Exception {
    DDSpan span = gatewayServerSpan("/local/42");

    assertEquals("/local/{id}", String.valueOf(span.getTag(HTTP_ROUTE)));
  }
}
