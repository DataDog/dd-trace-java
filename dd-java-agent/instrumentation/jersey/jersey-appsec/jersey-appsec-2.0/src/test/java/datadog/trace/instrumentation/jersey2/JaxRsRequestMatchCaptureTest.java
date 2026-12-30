package datadog.trace.instrumentation.jersey2;

import static datadog.trace.bootstrap.ContextStores.getContextStore;
import static datadog.trace.bootstrap.ContextStores.getContextStoreId;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import datadog.trace.agent.tooling.WeakMaps;
import datadog.trace.api.appsec.route.JaxRsRequestMatch;
import datadog.trace.api.appsec.route.JaxRsRouteParser;
import datadog.trace.api.appsec.route.RouteTemplate;
import datadog.trace.bootstrap.ActiveSubsystems;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer.TracerAPI;
import datadog.trace.test.junit.utils.context.AllowContextTestingExtension;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.ws.rs.GET;
import javax.ws.rs.Path;
import org.glassfish.jersey.server.model.Resource;
import org.glassfish.jersey.server.model.ResourceMethod;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;

@ExtendWith({AllowContextTestingExtension.class, LegacyContextTestingExtension.class})
class JaxRsRequestMatchCaptureTest {

  private static final ContextStore<Object, Object> REQUEST_MATCHES =
      getContextStore(
          getContextStoreId(AgentSpan.class.getName(), JaxRsRequestMatch.class.getName()));

  private static final URI BASE_URI = URI.create("http://localhost:8080/c%20x/api/");
  private static final Map<String, ?> BOUND_VALUES = singletonMap("path", singletonList("a/b"));

  private final List<AgentSpan> storeKeys = new ArrayList<>();
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
  private final Logger logger = (Logger) LoggerFactory.getLogger(JaxRsRequestMatchCapture.class);
  private Level loggerLevel;
  private boolean appSecActive;

  /** The global context store needs a WeakMap supplier, which only the agent registers. */
  @BeforeAll
  static void registerWeakMapSupplier() {
    WeakMaps.registerAsSupplier();
  }

  @BeforeEach
  void activateAppSec() {
    appSecActive = ActiveSubsystems.APPSEC_ACTIVE;
    ActiveSubsystems.APPSEC_ACTIVE = true;
  }

  @BeforeEach
  void captureLogs() {
    loggerLevel = logger.getLevel();
    logger.setLevel(Level.DEBUG);
    logged.start();
    logger.addAppender(logged);
  }

  @AfterEach
  void restoreLogs() {
    logger.detachAppender(logged);
    logger.setLevel(loggerLevel);
  }

  @AfterEach
  void restoreAppSec() {
    ActiveSubsystems.APPSEC_ACTIVE = appSecActive;
  }

  @AfterEach
  void clearStore() {
    for (AgentSpan key : storeKeys) {
      if (key != null) {
        REQUEST_MATCHES.remove(key);
      } else if (lookUpNullKey() != null) {
        REQUEST_MATCHES.remove(null);
      }
    }
  }

  /**
   * The value stored under a null key. Some WeakMap suppliers (the agent's) reject a null key,
   * which means nothing can be stored under it.
   */
  private static Object lookUpNullKey() {
    try {
      return REQUEST_MATCHES.get(null);
    } catch (NullPointerException e) {
      return null;
    }
  }

  @Test
  void storesTheDecodedPrefixAndTheBoundValues() {
    AgentSpan localRoot = localRoot();

    JaxRsRequestMatchCapture.capture(spanUnder(localRoot), BASE_URI, BOUND_VALUES, null);

    JaxRsRequestMatch match = (JaxRsRequestMatch) REQUEST_MATCHES.get(localRoot);
    assertEquals("/c x/api/", match.prefix());
    assertEquals("/c%20x/api/files/{path}", render("/files/{path: .*}", match));
  }

  @Test
  void removesThePathParametersOfTheBasePath() {
    AgentSpan localRoot = localRoot();

    JaxRsRequestMatchCapture.capture(
        spanUnder(localRoot),
        URI.create("http://localhost:8080/ctx;jsessionid=abc/api;x=y/"),
        BOUND_VALUES,
        null);

    JaxRsRequestMatch match = (JaxRsRequestMatch) REQUEST_MATCHES.get(localRoot);
    assertEquals("/ctx/api/", match.prefix());
    assertEquals("/ctx/api/files/{path}", render("/files/{path: .*}", match));
  }

  @Test
  void anEmptyRawPathStoresARootMatch() {
    AgentSpan localRoot = localRoot();

    JaxRsRequestMatchCapture.capture(
        spanUnder(localRoot), URI.create("http://localhost:8080"), singletonMap("path", ""), null);

    JaxRsRequestMatch match = (JaxRsRequestMatch) REQUEST_MATCHES.get(localRoot);
    assertEquals("", match.prefix());
    assertEquals("/files", render("/files/{path: .*}", match));
  }

  @Test
  void aNullBaseUriStoresNothing() {
    AgentSpan localRoot = localRoot();

    JaxRsRequestMatchCapture.capture(spanUnder(localRoot), null, BOUND_VALUES, null);

    assertNull(REQUEST_MATCHES.get(localRoot));
  }

  @Test
  void aNullRawPathStoresNothing() {
    AgentSpan localRoot = localRoot();

    // an opaque URI has no path
    JaxRsRequestMatchCapture.capture(
        spanUnder(localRoot), URI.create("mailto:a@example.com"), BOUND_VALUES, null);

    assertNull(REQUEST_MATCHES.get(localRoot));
  }

  @Test
  void noActiveSpanStoresNothing() {
    JaxRsRequestMatchCapture.capture(null, BASE_URI, BOUND_VALUES, null);

    // the guard returns early: nothing failed and was swallowed
    assertTrue(logged.list.isEmpty(), () -> "unexpected log: " + logged.list);
  }

  @Test
  void noLocalRootStoresNothing() {
    AgentSpan span = mock(AgentSpan.class);
    lenient().when(span.get(any())).thenCallRealMethod();
    storeKeys.add(span);

    JaxRsRequestMatchCapture.capture(span, BASE_URI, BOUND_VALUES, null);

    verify(span).getLocalRootSpan();
    assertNull(REQUEST_MATCHES.get(span));
    // the guard returns early: nothing stored under the null local root, nothing swallowed
    storeKeys.add(null);
    assertNull(lookUpNullKey());
    assertTrue(logged.list.isEmpty(), () -> "unexpected log: " + logged.list);
  }

  @Test
  void aFailingActiveSpanLookupDoesNotThrow() {
    TracerAPI tracer = mock(TracerAPI.class);
    when(tracer.currentContext()).thenThrow(new IllegalStateException("boom"));
    TracerAPI previous = AgentTracer.get();
    AgentTracer.forceRegister(tracer);
    try {
      assertDoesNotThrow(
          () -> JaxRsRequestMatchCapture.capture(new RoutingContext(BOUND_VALUES), BASE_URI, null));
    } finally {
      AgentTracer.forceRegister(previous);
    }
  }

  @Test
  void keepsASubResourceMark() {
    AgentSpan localRoot = localRoot();
    REQUEST_MATCHES.put(localRoot, JaxRsRequestMatch.SUBRESOURCE);

    JaxRsRequestMatchCapture.capture(spanUnder(localRoot), BASE_URI, BOUND_VALUES, null);

    assertSame(JaxRsRequestMatch.SUBRESOURCE, REQUEST_MATCHES.get(localRoot));
  }

  @Test
  void storesNothingWhenAppSecIsInactive() {
    ActiveSubsystems.APPSEC_ACTIVE = false;
    AgentSpan localRoot = localRoot();

    JaxRsRequestMatchCapture.capture(spanUnder(localRoot), BASE_URI, BOUND_VALUES, null);

    assertNull(REQUEST_MATCHES.get(localRoot));
  }

  @Test
  void readsTheBoundValuesOfTheRoutingContext() {
    AgentSpan localRoot = localRoot();

    JaxRsRequestMatchCapture.capture(
        spanUnder(localRoot), new RoutingContext(BOUND_VALUES), BASE_URI, null);

    JaxRsRequestMatch match = (JaxRsRequestMatch) REQUEST_MATCHES.get(localRoot);
    assertEquals("/c x/api/", match.prefix());
    assertEquals("/c%20x/api/files/{path}", render("/files/{path: .*}", match));
  }

  @Test
  void readsTheFieldOfASuperclass() {
    AgentSpan localRoot = localRoot();

    JaxRsRequestMatchCapture.capture(
        spanUnder(localRoot), new RoutingContextSubclass(BOUND_VALUES), BASE_URI, null);

    JaxRsRequestMatch match = (JaxRsRequestMatch) REQUEST_MATCHES.get(localRoot);
    assertEquals("/c%20x/api/files/{path}", render("/files/{path: .*}", match));
  }

  @Test
  void aNullFieldValueStoresAMatchWithoutBoundValues() {
    AgentSpan localRoot = localRoot();

    JaxRsRequestMatchCapture.capture(
        spanUnder(localRoot), new RoutingContext(null), BASE_URI, null);

    JaxRsRequestMatch match = (JaxRsRequestMatch) REQUEST_MATCHES.get(localRoot);
    assertEquals("/c%20x/api/files", render("/files/{path: .*}", match));
  }

  @Test
  void aRoutingContextWithoutTheFieldStoresNothingAndLogsOnce() {
    AgentSpan localRoot = localRoot();
    AgentSpan span = spanUnder(localRoot);

    assertDoesNotThrow(
        () -> JaxRsRequestMatchCapture.capture(span, new NoTemplateValues(), BASE_URI, null));
    assertDoesNotThrow(
        () -> JaxRsRequestMatchCapture.capture(span, new NoTemplateValues(), BASE_URI, null));

    assertNull(REQUEST_MATCHES.get(localRoot));
    assertEquals(1, logged.list.size(), () -> "expected one log: " + logged.list);
  }

  @Test
  void aFieldThatIsNotAMapStoresNothing() {
    AgentSpan localRoot = localRoot();

    assertDoesNotThrow(() ->
        JaxRsRequestMatchCapture.capture(
            spanUnder(localRoot), new NotAMapTemplateValues(), BASE_URI, null));

    assertNull(REQUEST_MATCHES.get(localRoot));
  }

  @Test
  void aNullRoutingContextStoresNothing() {
    AgentSpan localRoot = localRoot();

    JaxRsRequestMatchCapture.capture(spanUnder(localRoot), (Object) null, BASE_URI, null);

    assertNull(REQUEST_MATCHES.get(localRoot));
    assertTrue(logged.list.isEmpty(), () -> "unexpected log: " + logged.list);
  }

  @Test
  void aDotSegmentStoresNothingAndClearsAnEarlierMatch() {
    AgentSpan localRoot = localRoot();
    AgentSpan span = spanUnder(localRoot);
    JaxRsRequestMatchCapture.capture(span, BASE_URI, BOUND_VALUES, null);

    JaxRsRequestMatchCapture.capture(
        span, URI.create("http://localhost:8080/ctx/../api/"), BOUND_VALUES, null);

    assertNull(REQUEST_MATCHES.get(localRoot));
  }

  @Test
  void storesTheDispatchedMethod() throws Exception {
    AgentSpan localRoot = localRoot();
    Method get = Endpoint.class.getMethod("get");

    JaxRsRequestMatchCapture.capture(
        spanUnder(localRoot), new RoutingContext(BOUND_VALUES), BASE_URI, get);

    JaxRsRequestMatch match = (JaxRsRequestMatch) REQUEST_MATCHES.get(localRoot);
    assertSame(get, match.resourceMethod());
  }

  @Test
  void readsTheHandlingMethodOfTheResourceMethod() throws Exception {
    ResourceMethod resourceMethod = Resource.from(Endpoint.class).getResourceMethods().get(0);

    assertEquals(
        Endpoint.class.getMethod("get"), JaxRsRequestMatchCapture.handlingMethod(resourceMethod));
  }

  @Test
  void anUnknownResourceMethodHasNoHandlingMethod() {
    assertNull(JaxRsRequestMatchCapture.handlingMethod(null));
  }

  private AgentSpan localRoot() {
    AgentSpan localRoot = mock(AgentSpan.class);
    lenient().when(localRoot.get(any())).thenCallRealMethod();
    storeKeys.add(localRoot);
    return localRoot;
  }

  private static AgentSpan spanUnder(AgentSpan localRoot) {
    AgentSpan span = mock(AgentSpan.class);
    lenient().when(span.get(any())).thenCallRealMethod();
    when(span.getLocalRootSpan()).thenReturn(localRoot);
    return span;
  }

  private static String render(String route, JaxRsRequestMatch match) {
    RouteTemplate template = JaxRsRouteParser.cached(route);
    return template.render(match.prefix(), match.presenceFor(template));
  }

  @Path("endpoint")
  public static class Endpoint {
    @GET
    public String get() {
      return "ok";
    }
  }

  /** Stands for Jersey's {@code UriRoutingContext}. */
  static class RoutingContext {
    @SuppressWarnings("unused")
    private final Map<String, ?> encodedTemplateValues;

    RoutingContext(Map<String, ?> encodedTemplateValues) {
      this.encodedTemplateValues = encodedTemplateValues;
    }
  }

  static final class RoutingContextSubclass extends RoutingContext {
    RoutingContextSubclass(Map<String, ?> encodedTemplateValues) {
      super(encodedTemplateValues);
    }
  }

  /** A Jersey version without the field. */
  static final class NoTemplateValues {}

  static final class NotAMapTemplateValues {
    @SuppressWarnings("unused")
    private final String encodedTemplateValues = "path=a/b";
  }
}
