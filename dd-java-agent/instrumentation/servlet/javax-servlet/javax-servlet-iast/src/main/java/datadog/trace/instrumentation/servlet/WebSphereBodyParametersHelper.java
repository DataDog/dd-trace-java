package datadog.trace.instrumentation.servlet;

import static datadog.trace.api.gateway.Events.EVENTS;

import datadog.trace.api.gateway.BlockResponseFunction;
import datadog.trace.api.gateway.CallbackProvider;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import javax.servlet.http.HttpServletRequest;

/**
 * Publishes the POST form parameters that WebSphere parsed from the request body (APPSEC-62022).
 *
 * <p>While {@code SRTServletRequest.parseParameters()} reads the body, the AppSec body wrapper is
 * skipped (WebSphere casts the stream to its own type), so the raw body never reaches the WAF. The
 * {@code getInputStream} advices set {@link #BODY_READ_ATTRIBUTE} when they skip the wrapper, and
 * the {@code parseParameters()} exit advice calls {@link #publishBodyParameters} to publish the
 * parsed body parameters as {@code requestBodyProcessed} instead. On Open Liberty the liberty
 * instrumentations already publish the parsed body, so nothing is published there.
 */
public final class WebSphereBodyParametersHelper {
  /** Request attribute set when the body is read by WebSphere without the AppSec wrapper. */
  public static final String BODY_READ_ATTRIBUTE = "datadog.websphere_unwrapped_body_read";

  /** Request attributes holding the original query string after an async dispatch or a forward. */
  private static final String[] ORIGINAL_QUERY_STRING_ATTRIBUTES = {
    "javax.servlet.async.query_string", "javax.servlet.forward.query_string"
  };

  /**
   * Whether a request class belongs to Open Liberty, whose webcontainer bundle (the one that holds
   * {@code SRTServletRequest}) also holds {@code com.ibm.ws.webcontainer.osgi.WebContainer}.
   */
  private static final ClassValue<Boolean> OPEN_LIBERTY =
      new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
          Class<?> requestClass = type;
          for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if ("com.ibm.ws.webcontainer.srt.SRTServletRequest".equals(c.getName())) {
              requestClass = c;
              break;
            }
          }
          ClassLoader loader = requestClass.getClassLoader();
          return loader != null
              && loader.getResource("com/ibm/ws/webcontainer/osgi/WebContainer.class") != null;
        }
      };

  private WebSphereBodyParametersHelper() {}

  /**
   * Publishes the body parameters of {@code req} to AppSec if the body was read without the AppSec
   * wrapper during {@code parseParameters()}.
   *
   * <p>Like the request body wrapper ({@code StoredCharBody#maybeNotifyAndBlock}), a blocking
   * action is enforced even when no blocking response can be committed here: traditional WebSphere
   * installs no {@link BlockResponseFunction}, and the caller's exception stops the request.
   *
   * @return true if AppSec asked to block the request and the caller must throw a {@code
   *     BlockingException}
   */
  public static boolean publishBodyParameters(HttpServletRequest req) {
    if (req.getAttribute(BODY_READ_ATTRIBUTE) == null) {
      return false;
    }
    req.removeAttribute(BODY_READ_ATTRIBUTE);
    if (OPEN_LIBERTY.get(req.getClass())) {
      return false;
    }

    AgentSpan span = AgentTracer.activeSpan();
    if (span == null) {
      return false;
    }
    RequestContext reqCtx = span.getRequestContext();
    if (reqCtx == null || reqCtx.getData(RequestContextSlot.APPSEC) == null) {
      return false;
    }

    CallbackProvider cbp = AgentTracer.get().getCallbackProvider(RequestContextSlot.APPSEC);
    BiFunction<RequestContext, Object, Flow<Void>> callback =
        cbp.getCallback(EVENTS.requestBodyProcessed());
    if (callback == null) {
      return false;
    }

    Map<String, List<String>> bodyParameters = bodyParameters(req);
    if (bodyParameters.isEmpty()) {
      return false;
    }

    Flow<Void> flow = callback.apply(reqCtx, bodyParameters);
    Flow.Action action = flow.getAction();
    if (!(action instanceof Flow.Action.RequestBlockingAction)) {
      return false;
    }
    BlockResponseFunction blockResponseFunction = reqCtx.getBlockResponseFunction();
    if (blockResponseFunction != null) {
      blockResponseFunction.tryCommitBlockingResponse(
          reqCtx, (Flow.Action.RequestBlockingAction) action);
    }
    return true;
  }

  /**
   * Returns the request parameters minus the ones that come from a query string. The servlet API
   * merges both sources, and the query parameters are already published as {@code
   * server.request.query}. After an async dispatch or a forward, the original query string is only
   * in the request attributes defined by the servlet specification. The container can copy the same
   * query string to several of them (forward attributes copied to the async ones), so each distinct
   * query string is subtracted once.
   */
  static Map<String, List<String>> bodyParameters(HttpServletRequest req) {
    String encoding = req.getCharacterEncoding();
    Set<String> queryStrings = new LinkedHashSet<>();
    if (req.getQueryString() != null) {
      queryStrings.add(req.getQueryString());
    }
    for (String attribute : ORIGINAL_QUERY_STRING_ATTRIBUTES) {
      Object queryString = req.getAttribute(attribute);
      if (queryString instanceof String) {
        queryStrings.add((String) queryString);
      }
    }
    Map<String, List<String>> queryParameters = new HashMap<>();
    for (String queryString : queryStrings) {
      parseQuery(queryString, encoding, queryParameters);
    }

    Map<String, List<String>> result = new LinkedHashMap<>();
    Enumeration<?> names = req.getParameterNames();
    while (names != null && names.hasMoreElements()) {
      Object name = names.nextElement();
      if (!(name instanceof String)) {
        continue;
      }
      String[] parameterValues = req.getParameterValues((String) name);
      if (parameterValues == null) {
        continue;
      }
      List<String> values = new ArrayList<>(Arrays.asList(parameterValues));
      List<String> fromQuery = queryParameters.get(name);
      if (fromQuery != null) {
        for (String queryValue : fromQuery) {
          values.remove(queryValue);
        }
      }
      if (!values.isEmpty()) {
        result.put((String) name, values);
      }
    }
    return result;
  }

  /** Adds each decoded name and value of {@code queryString} to {@code result}. */
  private static void parseQuery(
      String queryString, String encoding, Map<String, List<String>> result) {
    if (queryString == null || queryString.isEmpty()) {
      return;
    }
    String charset = encoding != null ? encoding : "UTF-8";
    int start = 0;
    while (start <= queryString.length()) {
      int end = queryString.indexOf('&', start);
      if (end < 0) {
        end = queryString.length();
      }
      String pair = queryString.substring(start, end);
      start = end + 1;
      if (pair.isEmpty()) {
        continue;
      }
      int eq = pair.indexOf('=');
      String name = eq >= 0 ? pair.substring(0, eq) : pair;
      String value = eq >= 0 ? pair.substring(eq + 1) : "";
      try {
        name = URLDecoder.decode(name, charset);
        value = URLDecoder.decode(value, charset);
      } catch (Exception e) {
        // keep the raw pair: a value that is not subtracted is published once more as body
      }
      List<String> values = result.get(name);
      if (values == null) {
        values = new ArrayList<>();
        result.put(name, values);
      }
      values.add(value);
    }
  }
}
