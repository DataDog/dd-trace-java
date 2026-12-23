package datadog.trace.core.datastreams;

import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.StatsPoint;
import datadog.trace.api.datastreams.TransactionInfo;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class BusinessTransactions {
  static final String START_PREFIX = "bt-start:";
  static final String HOP_PREFIX = "bt-hop:";

  private static final Logger log = LoggerFactory.getLogger(BusinessTransactions.class);

  private final List<Route> routes;

  private BusinessTransactions(List<Route> routes) {
    this.routes = routes;
  }

  static BusinessTransactions parse(String config) {
    if (config == null || config.trim().isEmpty()) {
      return new BusinessTransactions(Collections.emptyList());
    }
    List<Route> routes = new ArrayList<>();
    for (String entry : config.split(",")) {
      String[] parts = entry.trim().split("\\s+");
      if (parts.length != 2 || !parts[1].startsWith("/")) {
        log.warn("Ignoring invalid business transaction '{}', expected '<METHOD> /path'", entry);
        continue;
      }
      routes.add(new Route(parts[0].toUpperCase(Locale.ROOT), parts[1]));
    }
    return new BusinessTransactions(routes);
  }

  boolean isEmpty() {
    return routes.isEmpty();
  }

  String match(String method, String path) {
    if (method == null || path == null) {
      return null;
    }
    String[] segments = null;
    for (Route route : routes) {
      if (!route.method.equalsIgnoreCase(method)) {
        continue;
      }
      if (segments == null) {
        segments = segments(path);
      }
      if (route.matches(segments)) {
        return route.name;
      }
    }
    return null;
  }

  static TransactionInfo record(StatsPoint point) {
    DataStreamsTags tags = point.getTags();
    String id = String.format("%016x", point.getTransactionId());
    if (point.getTransactionPath() != null) {
      String name = value(tags.getBusinessTransaction());
      return new TransactionInfo(
          id + " " + point.getTransactionPath(), point.getTimestampNanos(), START_PREFIX + name);
    }
    return new TransactionInfo(
        id,
        point.getTimestampNanos(),
        HOP_PREFIX
            + value(tags.getDirection())
            + ":"
            + value(tags.getType())
            + ":"
            + value(tags.getTopic()));
  }

  private static String value(String tag) {
    return tag != null ? tag.substring(tag.indexOf(':') + 1) : "";
  }

  private static String[] segments(String path) {
    int end = path.length() > 1 && path.endsWith("/") ? path.length() - 1 : path.length();
    return path.substring(0, end).split("/", -1);
  }

  private static final class Route {
    final String method;
    final String name;
    final String[] segments;

    Route(String method, String path) {
      this.method = method;
      this.name = method + " " + path;
      this.segments = segments(path);
    }

    boolean matches(String[] actual) {
      if (actual.length != segments.length) {
        return false;
      }
      for (int i = 0; i < segments.length; i++) {
        String expected = segments[i];
        boolean variable = expected.startsWith("{") && expected.endsWith("}");
        if (variable ? actual[i].isEmpty() : !expected.equals(actual[i])) {
          return false;
        }
      }
      return true;
    }
  }
}
