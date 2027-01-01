package datadog.trace.instrumentation.vertx_web;

import datadog.trace.api.appsec.route.PresenceResolver;
import datadog.trace.api.appsec.route.RoutePart;
import datadog.trace.api.appsec.route.RoutePresence;
import java.util.Set;

/**
 * Test-only resolver from the RFC-1125 test-case presence notation, limited to what Vert.x routes
 * hold (required params and the unnamed trailing catch-all): {@code anon} is a present unnamed
 * catch-all, {@code anon=/} one that matched only {@code /}.
 */
final class RfcPresence {
  /**
   * Key of an unnamed parameter.
   */
  private static final String UNNAMED = "anon";
  /**
   * Suffix for a catch-all key that matched only {@code /}.
   */
  private static final String ONLY_SLASH = "=/";

  private RfcPresence() {
  }

  /**
   * Resolver from the set of present keys, or null (presence unknown) for a null set.
   */
  static PresenceResolver presence(final Set<String> present) {
    if (present == null) {
      return null;
    }
    return new PresenceResolver() {
      @Override
      public RoutePresence presenceOf(RoutePart.Param param) {
        String key = param.frameworkName() == null ? UNNAMED : param.frameworkName();
        if (present.contains(key)) {
          return RoutePresence.PRESENT;
        }
        return param.isCatchAll() && present.contains(key + ONLY_SLASH)
            ? RoutePresence.ABSENT_TRAILING_SLASH
            : RoutePresence.ABSENT;
      }

      @Override
      public RoutePresence presenceOf(RoutePart.Group group) {
        return RoutePresence.ABSENT;
      }
    };
  }
}
