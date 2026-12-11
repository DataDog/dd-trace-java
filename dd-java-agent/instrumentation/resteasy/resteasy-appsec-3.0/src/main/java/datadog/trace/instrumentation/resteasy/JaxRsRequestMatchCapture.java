package datadog.trace.instrumentation.resteasy;

import static datadog.trace.api.telemetry.LogCollector.EXCLUDE_TELEMETRY;
import static datadog.trace.bootstrap.ContextStores.getContextStore;
import static datadog.trace.bootstrap.ContextStores.getContextStoreId;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import datadog.trace.api.appsec.route.JaxRsRequestMatch;
import datadog.trace.api.appsec.route.NormalizedRouteHelper;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stores what RESTEasy matched for the current request under the local root span, where the JAX-RS
 * annotations decorators read it to tag {@code _dd.appsec.normalized_route}. The store id must
 * match the one the decorators use.
 */
public final class JaxRsRequestMatchCapture {
  private static final Logger log = LoggerFactory.getLogger(JaxRsRequestMatchCapture.class);
  private static final ContextStore<Object, Object> REQUEST_MATCHES = getContextStore(
      getContextStoreId(AgentSpan.class.getName(), JaxRsRequestMatch.class.getName())
  );

  private JaxRsRequestMatchCapture() {
  }

  /**
   * Stores nothing when the base URI or its raw path is unknown (no prefix, so no tag; an empty
   * path is the root prefix), when the path has a {@code .} or {@code ..} segment, or when a
   * sub-resource locator already marked the request with {@link JaxRsRequestMatch#SUBRESOURCE}.
   *
   * @param baseUri the request's base URI (what RESTEasy served before the matched path), or null
   * @param boundValues the path parameters RESTEasy bound, by name
   * @param resourceMethod the resource method RESTEasy invokes, or null when unknown
   */
  public static void capture(URI baseUri, Map<String, ?> boundValues, Method resourceMethod) {
    try {
      capture(baseUri == null ? null : activeSpan(), baseUri, boundValues, resourceMethod);
    } catch (Throwable t) {
      log.debug(EXCLUDE_TELEMETRY, "Failed to capture the JAX-RS request match", t);
    }
  }

  /**
   * Same as {@link #capture(URI, Map, Method)} with {@code span} as the active span. Also stores
   * nothing without an active span or local root, or when {@link NormalizedRouteHelper#isEnabled()}
   * is false.
   */
  @VisibleForTesting
  static void capture(
      AgentSpan span,
      URI baseUri,
      Map<String, ?> boundValues,
      Method resourceMethod
  ) {
    try {
      String rawBasePath = baseUri == null ? null : baseUri.getRawPath();
      AgentSpan localRoot = rawBasePath == null
          || span == null
          || !NormalizedRouteHelper.isEnabled()
          ? null
          : span.getLocalRootSpan();
      if (localRoot == null || REQUEST_MATCHES.get(localRoot) == JaxRsRequestMatch.SUBRESOURCE) {
        return;
      }
      JaxRsRequestMatch match = JaxRsRequestMatch.of(rawBasePath, boundValues, resourceMethod);
      if (match == null) {
        // unknown prefix (dot segments): no tag, not even from an earlier match
        REQUEST_MATCHES.remove(localRoot);
      } else {
        REQUEST_MATCHES.put(localRoot, match);
      }
    } catch (Throwable t) {
      log.debug(EXCLUDE_TELEMETRY, "Failed to capture the JAX-RS request match", t);
    }
  }
}
