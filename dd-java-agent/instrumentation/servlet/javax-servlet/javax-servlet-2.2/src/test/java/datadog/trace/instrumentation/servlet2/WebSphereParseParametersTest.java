package datadog.trace.instrumentation.servlet2;

import static datadog.trace.api.gateway.Events.EVENTS;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.instrumentation.servlet2.Servlet2Decorator.DECORATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ibm.ws.webcontainer.srt.SRTServletRequest;
import com.ibm.ws.webcontainer.srt.http.HttpInputStream;
import datadog.appsec.api.blocking.BlockingContentType;
import datadog.appsec.api.blocking.BlockingException;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.gateway.BlockResponseFunction;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.api.gateway.SubscriptionService;
import datadog.trace.api.http.StoredBodySupplier;
import datadog.trace.api.internal.TraceSegment;
import datadog.trace.bootstrap.ActiveSubsystems;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.instrumentation.servlet.WebSphereBodyParametersHelper;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
  // what requestBodyProcessed received, and whether it answers with a blocking action
  private Object processedBody;
  private boolean blockOnProcessedBody;
  private boolean blockingCommitted;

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

  @Test
  void parsedBodyParametersArePublishedWithoutQueryParameters() throws Exception {
    SRTServletRequest request = new SRTServletRequest(BODY, "q=x&a=0");

    request.parseParameters();

    // the raw body was not wrapped, so the parsed body parameters are published instead; query
    // parameters are already published as server.request.query
    Map<String, List<String>> expected = new LinkedHashMap<>();
    expected.put("a", Collections.singletonList("1"));
    expected.put("b", Collections.singletonList("2"));
    assertEquals(expected, processedBody);
    assertNull(request.getAttribute(WebSphereBodyParametersHelper.BODY_READ_ATTRIBUTE));
  }

  @Test
  void blockingOnParsedBodyParametersThrowsBlockingException() {
    blockOnProcessedBody = true;
    RequestContext reqCtx = ((AgentSpan) span).getRequestContext();
    reqCtx.setBlockResponseFunction(
        new BlockResponseFunction() {
          @Override
          public boolean tryCommitBlockingResponse(
              TraceSegment segment,
              int statusCode,
              BlockingContentType templateType,
              Map<String, String> extraHeaders,
              String securityResponseId) {
            blockingCommitted = true;
            return true;
          }
        });
    SRTServletRequest request = new SRTServletRequest(BODY);

    assertThrows(BlockingException.class, request::parseParameters);

    assertTrue(blockingCommitted);
    assertEquals(0, CallDepthThreadLocalMap.getCallDepth(ServletRequest.class));
  }

  @Test
  void blockingWithoutBlockResponseFunctionStillThrows() {
    // traditional WebSphere installs no BlockResponseFunction
    blockOnProcessedBody = true;
    SRTServletRequest request = new SRTServletRequest(BODY);

    assertThrows(BlockingException.class, request::parseParameters);

    assertEquals(0, CallDepthThreadLocalMap.getCallDepth(ServletRequest.class));
  }

  @Test
  void originalQueryCopiedToSeveralAttributesIsSubtractedOnce() throws Exception {
    // the container copies the forward attributes to the async ones after a forward and an async
    // dispatch; the body repeats the original query parameter
    SRTServletRequest request = new SRTServletRequest("a=1");
    request.setAttribute("javax.servlet.forward.query_string", "a=1");
    request.setAttribute("javax.servlet.async.query_string", "a=1");

    request.parseParameters();

    assertEquals(Collections.singletonMap("a", Collections.singletonList("1")), processedBody);
  }

  @Test
  void applicationReadDoesNotPublishParsedBodyParameters() throws Exception {
    SRTServletRequest request = new SRTServletRequest(BODY);
    // the application reads the body through the wrapper first
    request.getInputStream();

    request.parseParameters();

    assertNull(processedBody);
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
        EVENTS.requestBodyProcessed(),
        new BiFunction<RequestContext, Object, Flow<Void>>() {
          @Override
          public Flow<Void> apply(RequestContext ctx, Object body) {
            processedBody = body;
            if (blockOnProcessedBody) {
              Flow.Action.RequestBlockingAction rba =
                  new Flow.Action.RequestBlockingAction(403, BlockingContentType.AUTO);
              return new Flow.ResultFlow<Void>(null) {
                @Override
                public Action getAction() {
                  return rba;
                }
              };
            }
            return Flow.ResultFlow.empty();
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
