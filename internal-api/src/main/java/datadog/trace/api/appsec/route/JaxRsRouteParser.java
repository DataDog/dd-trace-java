package datadog.trace.api.appsec.route;

import static datadog.trace.api.appsec.route.RoutePart.catchAll;
import static datadog.trace.api.appsec.route.RoutePart.constrainedParam;
import static datadog.trace.api.appsec.route.RoutePart.literal;
import static datadog.trace.api.appsec.route.RoutePart.param;
import datadog.trace.api.cache.DDCache;
import datadog.trace.api.cache.DDCaches;
import datadog.trace.api.internal.VisibleForTesting;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns a JAX-RS route (the class and method {@code @Path} values joined, as the JAX-RS decorators
 * pass it to {@code withRoute}) into a {@link RouteTemplate}:
 *
 * <ul>
 *   <li>{@code {name}} and {@code {name: regex}}, with optional whitespace around the name, the
 *       colon and the regex: parameter {@code name}. The regex is skipped by counting braces and
 *       backslash escapes, never compiled, and may contain {@code /}; segments are only split on a
 *       {@code /} outside braces;
 *   <li>a regex that may match {@code /} makes the parameter a catch-all, e.g. {@code {path: .*}}.
 *       Only regexes built from a small allowlist of pieces that cannot match {@code /} (see {@link
 *       #acceptsSlash(String)}) are slash-free; anything else is a catch-all;
 *   <li>everything else: static text. JAX-RS treats {@code %XX} in {@code @Path} as an escape, so a
 *       valid escape is decoded (as UTF-8) before the literal is encoded: {@code %c3%a9} and {@code
 *       é} both give {@code %C3%A9}, {@code %20} stays {@code %20}. The core always re-encodes
 *       literal text, so an escape of an unreserved character comes out decoded ({@code %7E} gives
 *       {@code ~}) and invalid UTF-8 gives U+FFFD. A {@code %} that does not start an escape is
 *       literal text ({@code %25}).
 * </ul>
 *
 * Unbalanced braces, a closing brace outside a parameter, or an empty or invalid name give {@link
 * RouteTemplate#NOT_EXPRESSIBLE}. Empty segments are ignored; a trailing {@code /} is kept.
 */
public final class JaxRsRouteParser {
  private static final Logger log = LoggerFactory.getLogger(JaxRsRouteParser.class);
  /**
   * Routes are declared in code, so their cardinality is low; 256 bounds odd apps.
   */
  private static final int CACHE_CAPACITY = 256;
  private static final DDCache<String, RouteTemplate> CACHE =
      DDCaches.newFixedSizeCache(CACHE_CAPACITY);
  /**
   * {@code literalStart} when no static text is pending.
   */
  private static final int NO_LITERAL = -1;
  private static final Function<String, RouteTemplate> SAFE_PARSE = safely(JaxRsRouteParser::parse);

  private JaxRsRouteParser() {
  }

  /**
   * Same as {@link #parse(String)} but backed by a bounded cache keyed by the route, for the
   * request hot path. Never returns null or throws.
   */
  public static RouteTemplate cached(String route) {
    return cached(CACHE, route, SAFE_PARSE);
  }

  @VisibleForTesting
  static RouteTemplate cached(DDCache<String, RouteTemplate> cache, String route) {
    return cached(cache, route, SAFE_PARSE);
  }

  @VisibleForTesting
  static RouteTemplate cached(
      DDCache<String, RouteTemplate> cache,
      String route,
      Function<String, RouteTemplate> producer
  ) {
    // null cannot be a cache key, and empty is not worth an entry
    if (route == null || route.isEmpty()) {
      return RouteTemplate.NOT_EXPRESSIBLE;
    }
    try {
      return cache.computeIfAbsent(route, producer);
    } catch (Throwable t) {
      // an Error may be transient (e.g. OutOfMemoryError): the cache stores nothing when the
      // producer throws, so the next request retries
      log.debug("Failed to parse JAX-RS route {}", route, t);
      return RouteTemplate.NOT_EXPRESSIBLE;
    }
  }

  /**
   * Wraps {@code parser} so that a {@link RuntimeException} becomes a cached {@link
   * RouteTemplate#NOT_EXPRESSIBLE}: parsing is deterministic, so it would fail again for the same
   * route. Errors propagate so that {@link #cached} does not cache them.
   */
  @VisibleForTesting
  static Function<String, RouteTemplate> safely(final Function<String, RouteTemplate> parser) {
    return route -> {
      try {
        return parser.apply(route);
      } catch (RuntimeException e) {
        log.debug("Failed to parse JAX-RS route {}", route, e);
        return RouteTemplate.NOT_EXPRESSIBLE;
      }
    };
  }

  /**
   * Parses a JAX-RS route in a single pass. Malformed input is not an error: it gives {@link
   * RouteTemplate#NOT_EXPRESSIBLE}.
   *
   * @return the template, or {@link RouteTemplate#NOT_EXPRESSIBLE} for null, empty or malformed
   *     routes
   */
  public static RouteTemplate parse(String route) {
    if (route == null || route.isEmpty()) {
      return RouteTemplate.NOT_EXPRESSIBLE;
    }
    RouteTemplate.Builder builder = RouteTemplate.builder();
    List<RoutePart> parts = new ArrayList<>();
    int len = route.length();
    int literalStart = NO_LITERAL;
    int i = 0;
    while (i < len) {
      char c = route.charAt(i);
      if (c == '/') {
        flushLiteral(route, literalStart, i, parts);
        literalStart = NO_LITERAL;
        endSegment(builder, parts);
        i++;
      } else if (c == '{') {
        flushLiteral(route, literalStart, i, parts);
        literalStart = NO_LITERAL;
        i = parseParam(route, i, parts);
        if (i < 0) {
          return RouteTemplate.NOT_EXPRESSIBLE;
        }
      } else if (c == '}') {
        return RouteTemplate.NOT_EXPRESSIBLE;
      } else {
        if (literalStart == NO_LITERAL) {
          literalStart = i;
        }
        i++;
      }
    }
    flushLiteral(route, literalStart, len, parts);
    endSegment(builder, parts);
    return builder.trailingSlash(len > 1 && route.charAt(len - 1) == '/').build();
  }

  /**
   * Adds the parameter opened at {@code open}: {@code name} or {@code name: regex}, with optional
   * whitespace. Returns the index after its closing brace, or -1 when it cannot be expressed.
   */
  private static int parseParam(String route, int open, List<RoutePart> parts) {
    int close = closingBrace(route, open);
    if (close < 0) {
      return -1;
    }
    int colon = route.indexOf(':', open + 1);
    int nameEnd = colon < 0 || colon > close ? close : colon;
    String name = route.substring(open + 1, nameEnd).trim();
    if (!isValidName(name)) {
      return -1;
    }
    String regex = nameEnd < close ? route.substring(nameEnd + 1, close).trim() : "";
    if (regex.isEmpty()) {
      parts.add(param(name));
    } else if (acceptsSlash(regex)) {
      parts.add(catchAll(name));
    } else {
      parts.add(constrainedParam(name));
    }
    return close + 1;
  }

  /**
   * JAX-RS names are letters, digits, {@code _}, {@code -} and {@code .}; never empty.
   */
  private static boolean isValidName(String name) {
    if (name.isEmpty()) {
      return false;
    }
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      if (!Character.isLetterOrDigit(c) && c != '_' && c != '-' && c != '.') {
        return false;
      }
    }
    return true;
  }

  /**
   * Index of the closing brace of the parameter opened at {@code open}, tracking nested braces and
   * backslash escapes of the regex; -1 when unbalanced.
   */
  private static int closingBrace(String route, int open) {
    int depth = 0;
    for (int i = open; i < route.length(); i++) {
      char c = route.charAt(i);
      if (c == '\\') {
        i++;
      } else if (c == '{') {
        depth++;
      } else if (c == '}' && --depth == 0) {
        return i;
      }
    }
    return -1;
  }

  /**
   * True when {@code regex} may match a {@code /}, decided by a static scan (the regex is never
   * compiled). A regex is slash-free only when it is built from an allowlist of pieces that cannot
   * match {@code /}: the literals {@code [A-Za-z0-9_-]}, the escapes {@code \d} and {@code \w}, the
   * quantifiers {@code +}, {@code *}, {@code ?}, {@code {n}}, {@code {n,}} and {@code {n,m}},
   * alternation, plain and {@code (?:} groups, a leading {@code ^}, {@code $}, and non-negated
   * character classes of plain characters, {@code \d}, {@code \w} and ranges that do not span
   * {@code /}. Anything outside the allowlist (e.g. {@code .}, any other escape, negated or nested
   * classes, flags, lookarounds, unbalanced groups) is a catch-all: a wrong true only resolves the
   * presence per request from the bound value, a wrong false would make the parameter mandatory.
   */
  @VisibleForTesting
  static boolean acceptsSlash(String regex) {
    int len = regex.length();
    int depth = 0;
    int i = 0;
    while (i < len) {
      char c = regex.charAt(i);
      if (isSafeLiteral(c) || c == '+' || c == '*' || c == '?' || c == '|' || c == '$') {
        i++;
      } else if (c == '\\') {
        if (!isSafeEscape(regex, i)) {
          return true;
        }
        i += 2;
      } else if (c == '[') {
        i = safeClassEnd(regex, i);
      } else if (c == '{') {
        i = safeQuantifierEnd(regex, i);
      } else if (c == '(') {
        if (i + 1 < len && regex.charAt(i + 1) == '?') {
          if (i + 2 >= len || regex.charAt(i + 2) != ':') {
            // flags, lookarounds, named and atomic groups
            return true;
          }
          i += 2;
        }
        depth++;
        i++;
      } else if (c == ')' && depth > 0) {
        depth--;
        i++;
      } else if (c == '^' && i == 0) {
        i++;
      } else {
        return true;
      }
      if (i < 0) {
        return true;
      }
    }
    return depth != 0;
  }

  /**
   * Literals that never match {@code /}: ASCII letters, digits, {@code _} and {@code -}.
   */
  private static boolean isSafeLiteral(char c) {
    return (c >= 'a' && c <= 'z')
        || (c >= 'A' && c <= 'Z')
        || (c >= '0' && c <= '9')
        || c == '_'
        || c == '-';
  }

  /**
   * Whether the backslash at {@code at} starts {@code \d} or {@code \w}.
   */
  private static boolean isSafeEscape(String regex, int at) {
    if (at + 1 >= regex.length()) {
      return false;
    }
    char e = regex.charAt(at + 1);
    return e == 'd' || e == 'w';
  }

  /**
   * Index after the {@code ]} closing the class opened at {@code open}, or -1 when the class is not
   * in the allowlist: negated, starting with {@code ]}, unterminated, holding a nested class, an
   * intersection, a {@code /}, an escape other than {@code \d} and {@code \w}, or a range that
   * spans {@code /} or has an escape as a bound. A {@code -} first or last is a literal.
   */
  private static int safeClassEnd(String regex, int open) {
    int len = regex.length();
    int i = open + 1;
    if (i < len && (regex.charAt(i) == '^' || regex.charAt(i) == ']')) {
      return -1;
    }
    while (i < len) {
      char c = regex.charAt(i);
      if (c == ']') {
        return i + 1;
      }
      if (c == '\\') {
        if (!isSafeEscape(regex, i)) {
          return -1;
        }
        i += 2;
      } else if (!isSafeClassChar(regex, i)) {
        return -1;
      } else if (i + 2 < len && regex.charAt(i + 1) == '-' && regex.charAt(i + 2) != ']') {
        char to = regex.charAt(i + 2);
        if (to == '\\' || !isSafeClassChar(regex, i + 2) || c > to || (c <= '/' && '/' <= to)) {
          return -1;
        }
        i += 3;
      } else {
        i++;
      }
    }
    return -1;
  }

  /**
   * A plain class member: not {@code /}, {@code [}, {@code ]} or the start of {@code &&}.
   */
  private static boolean isSafeClassChar(String regex, int at) {
    char c = regex.charAt(at);
    return c != '/'
        && c != '['
        && c != ']'
        && !(c == '&' && at + 1 < regex.length() && regex.charAt(at + 1) == '&');
  }

  /**
   * Index after the quantifier {@code {n}}, {@code {n,}} or {@code {n,m}} opened at {@code open},
   * or -1 when it is not one.
   */
  private static int safeQuantifierEnd(String regex, int open) {
    int len = regex.length();
    int i = skipDigits(regex, open + 1);
    if (i == open + 1) {
      return -1;
    }
    if (i < len && regex.charAt(i) == ',') {
      i = skipDigits(regex, i + 1);
    }
    return i < len && regex.charAt(i) == '}' ? i + 1 : -1;
  }

  private static int skipDigits(String regex, int from) {
    int i = from;
    while (i < regex.length() && regex.charAt(i) >= '0' && regex.charAt(i) <= '9') {
      i++;
    }
    return i;
  }

  /**
   * Adds the literal in {@code [start, end)} with its {@code %XX} escapes decoded.
   */
  private static void flushLiteral(String route, int start, int end, List<RoutePart> parts) {
    if (start != NO_LITERAL && end > start) {
      parts.add(literal(RouteEncoding.decodePath(route.substring(start, end))));
    }
  }

  private static void endSegment(RouteTemplate.Builder builder, List<RoutePart> parts) {
    if (!parts.isEmpty()) {
      builder.segment(parts.toArray(new RoutePart[0]));
      parts.clear();
    }
  }
}
