package datadog.trace.api.appsec.route;

import datadog.trace.api.internal.VisibleForTesting;
import java.util.Map;

/**
 * What a JAX-RS framework matched for the current request, captured by its routing advice (Jersey
 * {@code UriRoutingContext}, RESTEasy {@code ResteasyUriInfo}) and read by the JAX-RS decorators to
 * render {@code _dd.appsec.normalized_route}: the decoded mount prefix served before the route and
 * the path parameters bound from the URL. It holds the framework's bound-values map for the
 * duration of the request, not a copy: that map only contains strings, so it does not retain the
 * request, and its values are only read when the presence of an optional part is needed.
 */
public final class JaxRsRequestMatch {

  /**
   * Stored instead of a match once a sub-resource locator handled the request: its route is
   * truncated, so the decorators set no normalized route and the capture advices keep this entry.
   */
  public static final JaxRsRequestMatch SUBRESOURCE = new JaxRsRequestMatch(null, null);

  private final String prefix;
  private final Map<String, ?> boundValues;

  private JaxRsRequestMatch(String prefix, Map<String, ?> boundValues) {
    this.prefix = prefix;
    this.boundValues = boundValues;
  }

  /**
   * @param rawBasePath raw (encoded) path of the framework's base URI, e.g. {@code /ctx/api/}, or
   *     null when there is none; the {@code ;} parameters of its segments (e.g. {@code
   *     ;jsessionid=...}) are removed before decoding
   * @param boundValues path parameters bound by the framework (Jersey encoded template values,
   *     RESTEasy encoded path parameters), by name, with {@link String} or {@link java.util.List}
   *     values (the first element counts); kept by reference. Null or empty for none.
   * @return the match, or null when the decoded base path has a {@code .} or {@code ..} segment
   *     (e.g. a non-canonical context path): the prefix is unknown, so nothing is stored and no tag
   *     is set
   */
  public static JaxRsRequestMatch of(String rawBasePath, Map<String, ?> boundValues) {
    String prefix =
        rawBasePath == null
            ? null
            : RouteEncoding.decodePath(ServletMountPrefix.removeSemicolonContent(rawBasePath));
    if (hasDotSegment(prefix)) {
      return null;
    }
    return new JaxRsRequestMatch(
        prefix, boundValues == null || boundValues.isEmpty() ? null : boundValues);
  }

  /** True when a {@code /}-separated segment of {@code path} is exactly {@code .} or {@code ..}. */
  private static boolean hasDotSegment(String path) {
    if (path == null || path.indexOf('.') < 0) {
      return false;
    }
    int len = path.length();
    int start = 0;
    while (start <= len) {
      int end = path.indexOf('/', start);
      if (end < 0) {
        end = len;
      }
      int segmentLength = end - start;
      if ((segmentLength == 1 || segmentLength == 2)
          && path.charAt(start) == '.'
          && path.charAt(end - 1) == '.') {
        return true;
      }
      start = end + 1;
    }
    return false;
  }

  /** Decoded mount prefix (context path, servlet mount, application path), or null for none. */
  public String prefix() {
    return prefix;
  }

  /** The framework's bound-values map, or null when none were bound. */
  @VisibleForTesting
  Map<String, ?> boundValues() {
    return boundValues;
  }

  /**
   * Presence of the optional parts of {@code template} from the bound values; {@link
   * PresenceResolver#UNKNOWN} when the template has none (no allocation then).
   */
  public PresenceResolver presenceFor(RouteTemplate template) {
    return BoundValuesPresenceResolver.of(template, boundValues, null);
  }
}
