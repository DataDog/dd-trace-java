package dd.trace.instrumentation.springwebflux.gateway;

import static dd.trace.instrumentation.springwebflux.gateway.GatewayTestApplications.BACKEND_METHOD_HEADER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.utils.OkHttpUtils;
import datadog.trace.core.DDSpan;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Runs a Spring Cloud Gateway in front of a backend, both on Reactor Netty in this JVM, and returns
 * the gateway's server span for a request.
 *
 * <p>The configured route scenarios include:
 *
 * <ol>
 *   <li>{@code api-service}: {@code Path=/api/**}, {@code StripPrefix=1}
 *   <li>{@code tenant-a}: {@code Path=/tenant/**} and {@code Header=X-Tenant,a}
 *   <li>{@code tenant-b}: {@code Header=X-Tenant,b}, no path predicate
 *   <li>{@code forwarded}: {@code Path=/fwd/**}, forwards to the gateway's own catch-all {@code
 *       /**} handler
 * </ol>
 *
 * Sending {@code /tenant/x} with {@code X-Tenant: b} makes {@code tenant-a} write its matched path
 * before its header predicate rejects the request, and {@code tenant-b} is selected.
 */
@TestInstance(PER_CLASS)
abstract class AbstractGatewayRouteTest extends AbstractInstrumentationTest {

  private final OkHttpClient client = OkHttpUtils.client();
  private ConfigurableApplicationContext backend;
  private ConfigurableApplicationContext gateway;

  @BeforeAll
  void startApps() {
    backend =
        run(
            GatewayTestApplications.Backend.class,
            Collections.<String, Object>singletonMap("spring.cloud.gateway.enabled", false));
    String backendUri = "http://localhost:" + port(backend);

    Map<String, Object> routes = new HashMap<>();
    routes.put("gateway.test.backend-uri", backendUri);
    routes.put("spring.cloud.gateway.routes[0].id", "api-service");
    routes.put("spring.cloud.gateway.routes[0].uri", backendUri);
    routes.put("spring.cloud.gateway.routes[0].predicates[0]", "Path=/api/**");
    routes.put("spring.cloud.gateway.routes[0].filters[0]", "StripPrefix=1");
    routes.put("spring.cloud.gateway.routes[1].id", "tenant-a");
    routes.put("spring.cloud.gateway.routes[1].uri", backendUri);
    routes.put("spring.cloud.gateway.routes[1].predicates[0]", "Path=/tenant/**");
    routes.put("spring.cloud.gateway.routes[1].predicates[1]", "Header=X-Tenant,a");
    routes.put("spring.cloud.gateway.routes[2].id", "tenant-b");
    routes.put("spring.cloud.gateway.routes[2].uri", backendUri);
    routes.put("spring.cloud.gateway.routes[2].predicates[0]", "Header=X-Tenant,b");
    routes.put("spring.cloud.gateway.routes[3].id", "forwarded");
    routes.put("spring.cloud.gateway.routes[3].uri", "forward:/forwarded-target");
    routes.put("spring.cloud.gateway.routes[3].predicates[0]", "Path=/fwd/**");
    routes.put("spring.cloud.gateway.routes[4].id", "ingress-forward");
    routes.put("spring.cloud.gateway.routes[4].uri", "forward:/internal/target");
    routes.put("spring.cloud.gateway.routes[4].predicates[0]", "Path=/public/**");
    routes.put("spring.cloud.gateway.routes[5].id", "internal-target");
    routes.put("spring.cloud.gateway.routes[5].uri", backendUri);
    routes.put("spring.cloud.gateway.routes[5].predicates[0]", "Path=/internal/**");
    routes.put("spring.cloud.gateway.routes[6].id", "header-forward");
    routes.put("spring.cloud.gateway.routes[6].uri", "forward:/internal/fallback");
    routes.put("spring.cloud.gateway.routes[6].predicates[0]", "Header=X-Forward-Only,true");
    gateway = run(GatewayTestApplications.Gateway.class, routes);
  }

  @AfterAll
  void stopApps() {
    if (gateway != null) {
      gateway.close();
    }
    if (backend != null) {
      backend.close();
    }
  }

  private static ConfigurableApplicationContext run(Class<?> type, Map<String, Object> props) {
    SpringApplication app = new SpringApplication(type);
    app.setWebApplicationType(WebApplicationType.REACTIVE);
    Map<String, Object> all = new HashMap<>(props);
    all.put("server.port", 0);
    app.setDefaultProperties(all);
    return app.run();
  }

  private static int port(ConfigurableApplicationContext context) {
    return context.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
  }

  /**
   * Sends {@code GET path} to the gateway, expects a 200 and returns the root {@code netty.request}
   * span, which is the gateway's. The backend's server span is a child of it.
   *
   * @param headers alternating header names and values
   */
  DDSpan gatewayServerSpan(String path, String... headers) throws Exception {
    return gatewayServerSpanWithBackendMethod(path, null, headers);
  }

  /** Also checks the method received by the backend when an expected method is supplied. */
  DDSpan gatewayServerSpanWithBackendMethod(
      String path, String expectedBackendMethod, String... headers) throws Exception {
    Request.Builder request = new Request.Builder().url("http://localhost:" + port(gateway) + path);
    for (int i = 0; i < headers.length; i += 2) {
      request.header(headers[i], headers[i + 1]);
    }
    try (Response response = client.newCall(request.get().build()).execute()) {
      assertEquals(200, response.code());
      if (expectedBackendMethod != null) {
        assertEquals(expectedBackendMethod, response.header(BACKEND_METHOD_HEADER));
      }
    }
    // The gateway span is flushed in its own chunk, possibly after the backend's.
    blockUntilTracesMatch(traces -> findGatewayServerSpan(traces) != null);
    return findGatewayServerSpan(writer);
  }

  private static DDSpan findGatewayServerSpan(List<List<DDSpan>> traces) {
    for (List<DDSpan> trace : traces) {
      for (DDSpan span : trace) {
        if ("netty.request".contentEquals(span.getOperationName()) && span.getParentId() == 0) {
          return span;
        }
      }
    }
    return null;
  }
}
