package datadog.trace.instrumentation.springwebflux.server;

import datadog.trace.api.Config;
import java.lang.reflect.Method;
import org.springframework.web.server.ServerWebExchange;

/**
 * Reads the route that Spring Cloud Gateway matched for a request, so it can be used as {@code
 * http.route}. Gateway does not set {@code HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE}, it
 * keeps its routing state in its own exchange attributes instead.
 *
 * <p>Gateway classes are not on the compile classpath: attributes are read by name and the route id
 * through its public {@code getId()} method. The attribute names are {@code
 * ServerWebExchangeUtils.class.getName() + "." + name}.
 *
 * <p>Opt-in through {@code DD_TRACE_SPRING_CLOUD_GATEWAY_HTTP_ROUTE_ENABLED}.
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

  /**
   * {@code Route.getId()}, cached and refreshed for incompatible route classes. No anonymous class
   * or lambda here: every class of a helper must be listed in {@code helperClassNames()} or muzzle
   * skips the whole instrumentation.
   */
  private static volatile Method getId;

  private GatewayRoute() {}

  /**
   * @return the Gateway path pattern that matched the request, e.g. {@code /api/**}, or {@code
   *     null} when the feature is disabled, the request did not go through Gateway, or the matched
   *     path cannot be trusted.
   */
  public static String matchedPath(final ServerWebExchange exchange) {
    if (!ENABLED) {
      return null;
    }
    try {
      return resolve(
          exchange.getAttribute(ROUTE_ATTR),
          exchange.getAttribute(MATCHED_PATH_ATTR),
          exchange.getAttribute(MATCHED_PATH_ROUTE_ID_ATTR));
    } catch (final Throwable ignored) {
      // never break the request, fall back to the default resource name
      return null;
    }
  }

  /**
   * The matched path is only valid for the route that Gateway finally chose. Every candidate route
   * evaluates its predicates in turn and a {@code Path} predicate writes the attribute as soon as
   * it matches, even if a later predicate of that route rejects the request. So the id stored next
   * to the path must equal the id of the selected route.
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
}
