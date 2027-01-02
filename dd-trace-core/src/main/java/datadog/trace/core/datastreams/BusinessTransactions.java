package datadog.trace.core.datastreams;

import datadog.trace.api.DDSpanId;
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
    for (String rawEntry : split(config, ',')) {
      String entry = rawEntry.trim();
      int space = entry.indexOf(' ');
      String path = space > 0 ? entry.substring(space + 1).trim() : "";
      if (!path.startsWith("/") || path.indexOf(' ') >= 0) {
        log.warn("Ignoring invalid business transaction '{}', expected '<METHOD> /path'", entry);
        continue;
      }
      routes.add(new Route(entry.substring(0, space).toUpperCase(Locale.ROOT), path));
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
    String id = DDSpanId.toHexStringPadded(point.getTransactionId());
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
    return split(path.substring(0, end), '/').toArray(new String[0]);
  }

  private static List<String> split(String value, char separator) {
    List<String> parts = new ArrayList<>();
    int start = 0;
    for (int i = value.indexOf(separator); i >= 0; i = value.indexOf(separator, start)) {
      parts.add(value.substring(start, i));
      start = i + 1;
    }
    parts.add(value.substring(start));
    return parts;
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
