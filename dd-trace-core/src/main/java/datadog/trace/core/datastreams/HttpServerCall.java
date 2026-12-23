package datadog.trace.core.datastreams;

import datadog.trace.api.datastreams.InboxItem;
import datadog.trace.api.endpoint.EndpointResolver;

final class HttpServerCall implements InboxItem {
  final long hash;
  final String serviceNameOverride;
  final String method;
  final short statusCode;
  final boolean error;
  final long durationNanos;
  private final String route;
  private final Object url;
  private final long startNanos;

  HttpServerCall(
      long hash,
      String serviceNameOverride,
      String method,
      String route,
      Object url,
      short statusCode,
      boolean error,
      long startNanos,
      long durationNanos) {
    this.hash = hash;
    this.serviceNameOverride = serviceNameOverride;
    this.method = method;
    this.route = route;
    this.url = url;
    this.statusCode = statusCode;
    this.error = error;
    this.startNanos = startNanos;
    this.durationNanos = durationNanos;
  }

  long endNanos() {
    return startNanos + durationNanos;
  }

  String route() {
    if (EndpointResolver.isRouteEligible(route)) {
      return route;
    }
    String endpoint = EndpointResolver.computeEndpoint(url != null ? url.toString() : null);
    return endpoint != null ? endpoint : "";
  }
}
