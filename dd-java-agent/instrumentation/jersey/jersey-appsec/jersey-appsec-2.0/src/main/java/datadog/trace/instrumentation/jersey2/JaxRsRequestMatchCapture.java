package datadog.trace.instrumentation.jersey2;

import static datadog.trace.api.telemetry.LogCollector.EXCLUDE_TELEMETRY;
import static datadog.trace.bootstrap.ContextStores.getContextStore;
import static datadog.trace.bootstrap.ContextStores.getContextStoreId;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentSpan;

import datadog.trace.api.appsec.route.JaxRsRequestMatch;
import datadog.trace.api.appsec.route.NormalizedRouteHelper;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.Map;
import org.glassfish.jersey.server.model.Invocable;
import org.glassfish.jersey.server.model.ResourceMethod;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stores what Jersey matched for the current request under the local root span, where the JAX-RS
 * annotations decorators read it to tag {@code _dd.appsec.normalized_route}. The store id must
 * match the one the decorators use.
 */
public final class JaxRsRequestMatchCapture {

  private static final Logger log = LoggerFactory.getLogger(JaxRsRequestMatchCapture.class);

  private static final ContextStore<Object, Object> REQUEST_MATCHES =
      getContextStore(
          getContextStoreId(AgentSpan.class.getName(), JaxRsRequestMatch.class.getName()));

  /**
   * The {@code encodedTemplateValues} field of a routing context class (its path parameters, a
   * javax or jakarta {@code MultivaluedHashMap}, read as a {@link Map}), made accessible, or null
   * when the class has no such field or it cannot be made accessible. Read reflectively because
   * {@code getPathParameters} runs the WAF, and because an {@code @Advice.FieldValue} would fail
   * the whole transformation of the type when a Jersey version drops the field (muzzle does not
   * check field names).
   */
  private static final ClassValue<Field> ENCODED_TEMPLATE_VALUES =
      new ClassValue<Field>() {
        @Override
        protected Field computeValue(Class<?> type) {
          return encodedTemplateValuesField(type);
        }
      };

  private JaxRsRequestMatchCapture() {}

  /**
   * Stores what Jersey matched for the active span: the base URI and the bound path parameters,
   * read from {@code routingContext}, and the method that handles {@code resourceMethod}. Stores
   * nothing when its class has no readable {@code encodedTemplateValues} field. Never throws.
   *
   * @param routingContext the request's {@code UriRoutingContext}
   * @param baseUri the request's base URI (what Jersey served before the matched path), or null
   * @param resourceMethod the resource method Jersey matched, or null
   */
  public static void capture(Object routingContext, URI baseUri, ResourceMethod resourceMethod) {
    try {
      if (baseUri != null) {
        capture(currentSpan(), routingContext, baseUri, handlingMethod(resourceMethod));
      }
    } catch (Throwable t) {
      log.debug(EXCLUDE_TELEMETRY, "Failed to capture the JAX-RS request match", t);
    }
  }

  /**
   * The Java method that handles {@code resourceMethod} (on the resource class, or on the interface
   * or superclass that declares it), or null when unknown: the match then applies to any decorated
   * method. Never throws.
   */
  @VisibleForTesting
  static Method handlingMethod(ResourceMethod resourceMethod) {
    try {
      Invocable invocable = resourceMethod == null ? null : resourceMethod.getInvocable();
      return invocable == null ? null : invocable.getHandlingMethod();
    } catch (Throwable t) {
      log.debug(EXCLUDE_TELEMETRY, "Failed to read the Jersey handling method", t);
      return null;
    }
  }

  /**
   * Same as {@link #capture(Object, URI, ResourceMethod)} with {@code span} as the active span and
   * {@code resourceMethod} as the handling method.
   */
  @VisibleForTesting
  @SuppressWarnings("unchecked")
  static void capture(AgentSpan span, Object routingContext, URI baseUri, Method resourceMethod) {
    try {
      if (span == null || routingContext == null) {
        return;
      }
      Field field = ENCODED_TEMPLATE_VALUES.get(routingContext.getClass());
      if (field == null) {
        return;
      }
      capture(span, baseUri, (Map<String, ?>) field.get(routingContext), resourceMethod);
    } catch (Throwable t) {
      log.debug(EXCLUDE_TELEMETRY, "Failed to capture the JAX-RS request match", t);
    }
  }

  /**
   * Stores nothing when the base URI or its raw path is unknown (no prefix, so no tag; an empty
   * path is the root prefix), when the path has a {@code .} or {@code ..} segment, or when a
   * sub-resource locator already marked the request with {@link JaxRsRequestMatch#SUBRESOURCE}.
   *
   * @param span the active span, or null
   * @param baseUri the request's base URI, or null
   * @param boundValues the path parameters Jersey bound, by name
   * @param resourceMethod the method Jersey dispatches the request to, or null when unknown
   */
  @VisibleForTesting
  static void capture(
      AgentSpan span, URI baseUri, Map<String, ?> boundValues, Method resourceMethod) {
    try {
      String rawBasePath = baseUri == null ? null : baseUri.getRawPath();
      AgentSpan localRoot =
          rawBasePath == null || span == null || !NormalizedRouteHelper.isEnabled()
              ? null
              : span.getLocalRootSpan();
      if (localRoot == null || REQUEST_MATCHES.get(localRoot) == JaxRsRequestMatch.SUBRESOURCE) {
        return;
      }
      JaxRsRequestMatch match = JaxRsRequestMatch.of(rawBasePath, boundValues, resourceMethod);
      if (match == null) {
        // unknown prefix (dot segments): no tag, not even from an earlier match
        REQUEST_MATCHES.remove(localRoot);
      } else {
        REQUEST_MATCHES.put(localRoot, match);
      }
    } catch (Throwable t) {
      log.debug(EXCLUDE_TELEMETRY, "Failed to capture the JAX-RS request match", t);
    }
  }

  private static Field encodedTemplateValuesField(Class<?> type) {
    try {
      for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
        for (Field field : c.getDeclaredFields()) {
          if ("encodedTemplateValues".equals(field.getName())
              && Map.class.isAssignableFrom(field.getType())) {
            field.setAccessible(true);
            return field;
          }
        }
      }
      log.debug(
          EXCLUDE_TELEMETRY,
          "No encodedTemplateValues map field in {}: no JAX-RS normalized route",
          type.getName());
    } catch (Throwable t) {
      log.debug(
          EXCLUDE_TELEMETRY,
          "Cannot read encodedTemplateValues of {}: no JAX-RS normalized route",
          type.getName(),
          t);
    }
    return null;
  }
}
