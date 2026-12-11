package datadog.trace.instrumentation.springwebflux.server;

import datadog.trace.api.Config;
import datadog.trace.api.cache.DDCache;
import datadog.trace.api.cache.DDCaches;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.function.Function;
import org.springframework.http.HttpMethod;
import org.springframework.web.server.ServerWebExchange;

/**
 * Captures the ingress Spring Cloud Gateway route for use as {@code http.route}. Gateway keeps
 * routing state in its own exchange attributes instead of {@code
 * HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE}.
 *
 * <p>Forwarding shares those attributes and can select another Gateway route. Keep the first
 * decision, including an ineligible path, and the request method from before Gateway filters run.
 *
 * <p>Gateway classes are not on the compile classpath: attributes are read by name and the route id
 * through its public {@code getId()} method. The attribute names are {@code
 * ServerWebExchangeUtils.class.getName() + "." + name}.
 *
 * <p>Opt-in through {@code DD_TRACE_SPRING_CLOUD_GATEWAY_HTTP_ROUTE_ENABLED}. Only supported
 * built-in predicates composed with AND are eligible. Routes with OR, negation or opaque custom
 * predicates keep the normal fallback because the attributes do not identify the accepting branch.
 */
public final class GatewayRoute {

  private static final String PREFIX =
      "org.springframework.cloud.gateway.support.ServerWebExchangeUtils.";

  /**
   * {@code ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR}: the {@code Route} chosen for the request.
   */
  static final String ROUTE_ATTR = PREFIX + "gatewayRoute";

  /** {@code ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ATTR}: the matched pattern. */
  static final String MATCHED_PATH_ATTR = PREFIX + "gatewayPredicateMatchedPathAttr";

  /**
   * {@code ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ROUTE_ID_ATTR}: id of the route
   * that wrote {@link #MATCHED_PATH_ATTR}.
   */
  static final String MATCHED_PATH_ROUTE_ID_ATTR =
      PREFIX + "gatewayPredicateMatchedPathRouteIdAttr";

  private static final boolean ENABLED = Config.get().isSpringCloudGatewayHttpRouteEnabled();
  private static final String INGRESS_ROUTE_ATTR =
      "datadog.trace.instrumentation.springwebflux.GatewayIngressRoute";
  private static final GatewayRoute UNMATCHED = new GatewayRoute(null, null);

  private static final DDCache<Object, Boolean> CONJUNCTIONS =
      DDCaches.newFixedSizeIdentityCache(64);
  private static final PredicateCheck PREDICATE_CHECK = new PredicateCheck();

  /**
   * {@code Route.getId()}, cached and refreshed for incompatible route classes. No anonymous class
   * or lambda here: every class of a helper must be listed in {@code helperClassNames()} or muzzle
   * skips the whole instrumentation.
   */
  private static volatile Method getId;

  private final String path;
  private final String method;

  private GatewayRoute(final String path, final String method) {
    this.path = path;
    this.method = method;
  }

  /** Returns the ingress path pattern. */
  public String getPath() {
    return path;
  }

  /** Returns the ingress HTTP method name, or {@code null} when unavailable. */
  public String getMethod() {
    return method;
  }

  /**
   * @return the first eligible Gateway path and ingress method, or {@code null} when disabled, the
   *     exchange has no Gateway route, or the first Gateway selection cannot be trusted.
   */
  public static GatewayRoute ingressRoute(final ServerWebExchange exchange) {
    if (!ENABLED) {
      return null;
    }
    try {
      final Map<String, Object> attributes = exchange.getAttributes();
      final GatewayRoute recorded = (GatewayRoute) attributes.get(INGRESS_ROUTE_ATTR);
      if (recorded != null) {
        return recorded == UNMATCHED ? null : recorded;
      }
      final Object route = attributes.get(ROUTE_ATTR);
      if (route == null) {
        return null;
      }
      // Reserve fallback first so an inspection failure also remains ineligible on redispatch.
      final GatewayRoute previous =
          (GatewayRoute) attributes.putIfAbsent(INGRESS_ROUTE_ATTR, UNMATCHED);
      if (previous != null) {
        return previous == UNMATCHED ? null : previous;
      }
      if (!CONJUNCTIONS.computeIfAbsent(route, PREDICATE_CHECK)) {
        return null;
      }
      final String path =
          resolve(
              route, attributes.get(MATCHED_PATH_ATTR), attributes.get(MATCHED_PATH_ROUTE_ID_ATTR));
      if (path == null) {
        return null;
      }
      final HttpMethod method = exchange.getRequest().getMethod();
      final GatewayRoute ingress = new GatewayRoute(path, method != null ? method.name() : null);
      attributes.replace(INGRESS_ROUTE_ATTR, UNMATCHED, ingress);
      return ingress;
    } catch (final Throwable ignored) {
      // never break the request, fall back to the default resource name
      return null;
    }
  }

  /**
   * The matched path is only valid for the route that Gateway finally chose. Every candidate route
   * evaluates its predicates in turn and a {@code Path} predicate writes the attribute as soon as
   * it matches, even if a later predicate of that route rejects the request. So the id stored next
   * to the path must equal the id of the selected route. The caller also checks that the selected
   * route is a conjunction: the id cannot distinguish rejected branches within the same route.
   *
   * @param route value of {@link #ROUTE_ATTR}
   * @param matchedPath value of {@link #MATCHED_PATH_ATTR}
   * @param matchedRouteId value of {@link #MATCHED_PATH_ROUTE_ID_ATTR}
   */
  static String resolve(final Object route, final Object matchedPath, final Object matchedRouteId) {
    if (route == null || !(matchedPath instanceof String) || !(matchedRouteId instanceof String)) {
      return null;
    }
    final String path = (String) matchedPath;
    if (path.isEmpty() || !matchedRouteId.equals(routeId(route))) {
      return null;
    }
    return path;
  }

  private static String routeId(final Object route) {
    try {
      Method method = getId;
      if (method == null || !method.getDeclaringClass().isInstance(route)) {
        method = route.getClass().getMethod("getId");
        getId = method;
      }
      final Object id = method.invoke(route, (Object[]) null);
      return id instanceof String ? (String) id : null;
    } catch (final ReflectiveOperationException ignored) {
      return null;
    }
  }

  /**
   * Gateway leaves matched-path attributes behind when a branch fails. Only accept built-in leaf
   * predicates composed with AND; OR, negation and opaque custom predicates use the normal
   * fallback. Inspect the immutable route once per cache entry, without evaluating application
   * predicates.
   */
  static final class PredicateCheck implements Function<Object, Boolean> {
    private static final String ASYNC = "org.springframework.cloud.gateway.handler.AsyncPredicate$";
    private static final String SYNC =
        "org.springframework.cloud.gateway.handler.predicate.GatewayPredicate$";
    private static final String FACTORIES = "org.springframework.cloud.gateway.handler.predicate.";

    /** Bound stack depth and reflection work even when a predicate graph shares subtrees. */
    private static final int MAX_PREDICATE_NODES = 128;

    @Override
    public Boolean apply(final Object route) {
      try {
        Object predicate =
            route.getClass().getMethod("getPredicate").invoke(route, (Object[]) null);
        return isConjunction(predicate, new int[] {MAX_PREDICATE_NODES});
      } catch (final ReflectiveOperationException | RuntimeException ignored) {
        return false;
      }
    }

    private static boolean isConjunction(final Object predicate, final int[] remaining)
        throws ReflectiveOperationException {
      if (predicate == null || remaining[0]-- <= 0) {
        return false;
      }
      Class<?> type = predicate.getClass();
      String name = type.getName();
      if (name.equals(ASYNC + "AndAsyncPredicate") || name.equals(SYNC + "AndGatewayPredicate")) {
        return isConjunction(field(predicate, "left"), remaining)
            && isConjunction(field(predicate, "right"), remaining);
      }
      if (name.equals(ASYNC + "DefaultAsyncPredicate")
          || name.equals(SYNC + "GatewayPredicateWrapper")) {
        return isConjunction(field(predicate, "delegate"), remaining);
      }
      Class<?> factory = type.getEnclosingClass();
      return factory != null
          && factory.getName().startsWith(FACTORIES)
          && factory.getName().endsWith("RoutePredicateFactory");
    }

    private static Object field(final Object predicate, final String name)
        throws ReflectiveOperationException {
      Field field = predicate.getClass().getDeclaredField(name);
      field.setAccessible(true);
      return field.get(predicate);
    }
  }
}
