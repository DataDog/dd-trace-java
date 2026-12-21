package datadog.trace.instrumentation.servlet2;

import static datadog.trace.api.gateway.Events.EVENTS;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.instrumentation.servlet2.Servlet2Decorator.DECORATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ibm.ws.webcontainer.srt.SRTServletRequest;
import com.ibm.ws.webcontainer.srt.http.HttpInputStream;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.api.gateway.SubscriptionService;
import datadog.trace.api.http.StoredBodySupplier;
import datadog.trace.bootstrap.ActiveSubsystems;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import javax.servlet.ServletInputStream;
import javax.servlet.ServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Traditional WebSphere parses POST parameters by casting {@code getInputStream()} to its own
 * {@code HttpInputStream}, so the request body wrapper must not be returned to it (APPSEC-62022).
 * Servlet 2.x / 3.0 counterpart (tWAS 7 to 8.5) of the servlet-3 test. Uses test fakes of the
 * WebSphere classes, matched by name.
 */
class WebSphereParseParametersTest extends AbstractInstrumentationTest {
  private static final String WRAPPED_ATTRIBUTE = "datadog.wrapped_request_body";
  private static final String BODY = "a=1&b=2";

  // Object, because test-class fields can't name bootstrap types such as SubscriptionService
  private Object subscriptions;
  private Object span;
  private Object scope;
  private boolean appSecWasActive;

  @BeforeEach
  void startAppSecRequest() {
    subscribe();
    Context context = DECORATE.startSpan(new SRTServletRequest(""), Context.root());
    AgentSpan span = AgentSpan.fromContext(context);
    this.span = span;
    // the getInputStream advice needs an active APPSEC request context
    scope = activateSpan(span);
  }

  @AfterEach
  void finishAppSecRequest() {
    if (scope != null) {
      ((ContextScope) scope).close();
    }
    if (span != null) {
      ((AgentSpan) span).finish();
    }
    if (subscriptions != null) {
      ((SubscriptionService) subscriptions).reset();
      ActiveSubsystems.APPSEC_ACTIVE = appSecWasActive;
    }
  }

  @Test
  void applicationReadIsWrapped() {
    SRTServletRequest request = new SRTServletRequest(BODY);

    ServletInputStream is = request.getInputStream();

    // positive control: proves this setup triggers the wrapping
    assertInstanceOf(ServletInputStreamWrapper.class, is);
    assertEquals(Boolean.TRUE, request.getAttribute(WRAPPED_ATTRIBUTE));
  }

  @Test
  void containerParseParametersGetsTheContainerStream() throws Exception {
    SRTServletRequest request = new SRTServletRequest(BODY);

    // would throw ClassCastException if the stream were wrapped
    request.parseParameters();

    assertEquals(BODY, request.parsedBody);
    assertNull(request.getAttribute(WRAPPED_ATTRIBUTE));
    assertEquals(0, CallDepthThreadLocalMap.getCallDepth(ServletRequest.class));
    // the same request is still wrapped when the application reads the body afterwards
    assertInstanceOf(ServletInputStreamWrapper.class, request.getInputStream());
  }

  @Test
  void callDepthIsResetWhenParseParametersThrows() {
    SRTServletRequest request = new SRTServletRequest(BODY);
    request.failParsing = true;

    assertThrows(IllegalStateException.class, request::parseParameters);

    assertEquals(BODY, request.parsedBody);
    assertEquals(0, CallDepthThreadLocalMap.getCallDepth(ServletRequest.class));
    assertInstanceOf(ServletInputStreamWrapper.class, request.getInputStream());
  }

  @Test
  void containerStreamTypeIsKeptOutsideParseParameters() {
    // sanity check of the fake: the unwrapped stream is the container's own type
    SubscriptionService subscriptions = (SubscriptionService) this.subscriptions;
    subscriptions.reset();

    assertInstanceOf(HttpInputStream.class, new SRTServletRequest(BODY).getInputStream());
  }

  private void subscribe() {
    SubscriptionService subscriptions =
        (SubscriptionService) AgentTracer.get().getSubscriptionService(RequestContextSlot.APPSEC);
    this.subscriptions = subscriptions;
    appSecWasActive = ActiveSubsystems.APPSEC_ACTIVE;
    ActiveSubsystems.APPSEC_ACTIVE = true;
    // anonymous classes, not lambdas: a lambda's synthetic method on the test class would name
    // bootstrap types such as Flow
    subscriptions.registerCallback(
        EVENTS.requestStarted(),
        new Supplier<Flow<Object>>() {
          @Override
          public Flow<Object> get() {
            return new Flow.ResultFlow<>(new Object());
          }
        });
    subscriptions.registerCallback(
        EVENTS.requestBodyStart(),
        new BiFunction<RequestContext, StoredBodySupplier, Void>() {
          @Override
          public Void apply(RequestContext ctx, StoredBodySupplier body) {
            return null;
          }
        });
    subscriptions.registerCallback(
        EVENTS.requestBodyDone(),
        new BiFunction<RequestContext, StoredBodySupplier, Flow<Void>>() {
          @Override
          public Flow<Void> apply(RequestContext ctx, StoredBodySupplier body) {
            return Flow.ResultFlow.empty();
          }
        });
  }
}
