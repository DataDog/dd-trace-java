package datadog.trace.core.datastreams;

import datadog.trace.api.datastreams.DataStreamsTags;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounds the {@code http_route} values a process reports to {@link #MAX_ROUTES}; later routes are
 * reported as {@link #OTHER}. Caches the routed tags for each value.
 */
final class HttpRouteTags {
  static final int MAX_ROUTES = 50;
  static final String OTHER = "other";

  private final int maxRoutes;
  private final Set<String> admitted = ConcurrentHashMap.newKeySet();
  private final AtomicInteger usedSlots = new AtomicInteger();
  private final ConcurrentHashMap<String, Entry> cache = new ConcurrentHashMap<>();

  HttpRouteTags(int maxRoutes) {
    this.maxRoutes = maxRoutes;
  }

  /**
   * Returns the tag value for a route: {@code <METHOD> <route>}, or {@link #OTHER} once {@link
   * #MAX_ROUTES} distinct values have been admitted.
   */
  String value(CharSequence method, CharSequence route) {
    String value = method != null && method.length() > 0 ? method + " " + route : route.toString();
    if (admitted.contains(value)) {
      return value;
    }
    int slots;
    do {
      slots = usedSlots.get();
      if (slots >= maxRoutes) {
        return admitted.contains(value) ? value : OTHER;
      }
    } while (!usedSlots.compareAndSet(slots, slots + 1));
    if (!admitted.add(value)) {
      usedSlots.decrementAndGet();
    }
    return value;
  }

  /** Returns {@code base} with the given {@code http_route} value. */
  DataStreamsTags tags(DataStreamsTags base, String value) {
    Entry entry = cache.get(value);
    if (entry == null || entry.base != base) {
      entry = new Entry(base, base.withHttpRoute(value));
      cache.put(value, entry);
    }
    return entry.routed;
  }

  private static final class Entry {
    final DataStreamsTags base;
    final DataStreamsTags routed;

    Entry(DataStreamsTags base, DataStreamsTags routed) {
      this.base = base;
      this.routed = routed;
    }
  }
}
