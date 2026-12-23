package datadog.trace.core.datastreams;

import datadog.metrics.api.Histogram;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

final class HttpEndpointStats {
  static final int MAX_ROUTES = 512;
  static final String OVERFLOW_ROUTE = "tracer_blocked_value";

  private static final double NANOSECONDS_TO_SECOND = 1_000_000_000d;

  private final Set<String> routes = new HashSet<>();
  private final Map<Key, Histogram> durations = new HashMap<>();

  void add(HttpServerCall call) {
    String method = call.method;
    String route = call.route();
    String name = method + ' ' + route;
    if (!routes.contains(name)) {
      if (routes.size() < MAX_ROUTES) {
        routes.add(name);
      } else {
        method = "";
        route = OVERFLOW_ROUTE;
      }
    }
    durations
        .computeIfAbsent(
            new Key(call.hash, method, route, call.statusCode, call.error),
            key -> Histogram.newLogHistogram())
        .accept(call.durationNanos / NANOSECONDS_TO_SECOND);
  }

  Collection<Map.Entry<Key, Histogram>> entries() {
    return durations.entrySet();
  }

  static final class Key {
    final long hash;
    final String method;
    final String route;
    final short statusCode;
    final boolean error;

    Key(long hash, String method, String route, short statusCode, boolean error) {
      this.hash = hash;
      this.method = method;
      this.route = route;
      this.statusCode = statusCode;
      this.error = error;
    }

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof Key)) {
        return false;
      }
      Key that = (Key) o;
      return hash == that.hash
          && statusCode == that.statusCode
          && error == that.error
          && route.equals(that.route)
          && method.equals(that.method);
    }

    @Override
    public int hashCode() {
      return Objects.hash(hash, method, route, statusCode, error);
    }
  }
}
