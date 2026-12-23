package com.datadog.appsec.blocking;

import static com.datadog.appsec.event.data.KnownAddresses.USER_ID;
import static datadog.appsec.api.blocking.BlockingContentType.HTML;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datadog.appsec.event.ChangeableFlow;
import com.datadog.appsec.event.DataListener;
import com.datadog.appsec.event.EventDispatcher;
import com.datadog.appsec.event.data.Address;
import com.datadog.appsec.event.data.DataBundle;
import com.datadog.appsec.gateway.AppSecRequestContext;
import com.datadog.appsec.gateway.GatewayContext;
import datadog.appsec.api.blocking.BlockingContentType;
import datadog.appsec.api.blocking.BlockingDetails;
import datadog.trace.api.gateway.BlockResponseFunction;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.api.internal.TraceSegment;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer.TracerAPI;
import datadog.trace.test.util.DDJavaSpecification;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BlockingServiceImplTest extends DDJavaSpecification {

  private final EventDispatcher eps = new EventDispatcher();
  private final BlockingServiceImpl bs = new BlockingServiceImpl(eps);
  private TracerAPI origTracer;

  @BeforeEach
  void setup() {
    origTracer = AgentTracer.get();
  }

  @AfterEach
  void cleanup() {
    AgentTracer.forceRegister(origTracer);
  }

  @Test
  void shouldBlockUser() {
    // setup
    EventDispatcher.DataSubscriptionSet set = new EventDispatcher.DataSubscriptionSet();
    set.addSubscription(singletonList((Address<?>) USER_ID), new BlockingUserListener());
    eps.subscribeDataAvailable(set);

    AppSecRequestContext appSecRequestContext = mock(AppSecRequestContext.class);
    RequestContext requestContext = mock(RequestContext.class);
    doReturn(appSecRequestContext).when(requestContext).getData(RequestContextSlot.APPSEC);
    registerTracerWithActiveRequestContext(requestContext);

    // when
    BlockingDetails result = bs.shouldBlockUser("blocked.user");

    // then
    assertNotNull(result);
    assertEquals(HTML, result.blockingContentType);
    assertEquals(405, result.statusCode);

    // when
    result = bs.shouldBlockUser("not.blocked.user");

    // then
    assertNull(result);
  }

  @Test
  void shouldBlockUserWithNoActiveSpan() {
    // setup
    TracerAPI tracerApi = mock(TracerAPI.class);
    AgentTracer.forceRegister(tracerApi);
    when(tracerApi.activeSpan()).thenReturn(null);

    // when
    BlockingDetails result = bs.shouldBlockUser("foo.bar");

    // then
    assertNull(result);
    verify(tracerApi).activeSpan();
  }

  @Test
  void tryCommitBlockingResponse() {
    // setup
    TestBlockResponseFunction brf = new TestBlockResponseFunction(true);
    TraceSegment mts = mock(TraceSegment.class);
    AppSecRequestContext appSecCtx = mock(AppSecRequestContext.class);
    registerTracerWithActiveRequestContext(mockRequestContext(appSecCtx, mts, brf));
    Map<String, String> extraHeaders = singletonMap("X-Test", "value");

    // when
    boolean res = bs.tryCommitBlockingResponse(405, HTML, extraHeaders);

    // then
    assertTrue(res);
    brf.assertCalledOnceWith(mts, 405, HTML, extraHeaders);
    verify(mts).effectivelyBlocked();
    verify(appSecCtx, never()).reportBlockFailure();
  }

  @Test
  void tryCommitBlockingResponseWithFailedCommit() {
    // setup
    TestBlockResponseFunction brf = new TestBlockResponseFunction(false);
    TraceSegment mts = mock(TraceSegment.class);
    AppSecRequestContext appSecCtx = mock(AppSecRequestContext.class);
    registerTracerWithActiveRequestContext(mockRequestContext(appSecCtx, mts, brf));

    // when
    boolean res = bs.tryCommitBlockingResponse(405, HTML, emptyMap());

    // then
    assertFalse(res);
    brf.assertCalledOnceWith(mts, 405, HTML, emptyMap());
    verify(mts, never()).effectivelyBlocked();
    verify(appSecCtx).reportBlockFailure();
  }

  @Test
  void tryCommitBlockingResponseWithCommitThatThrows() {
    // setup
    BlockResponseFunction brf =
        (segment, statusCode, templateType, extraHeaders, securityResponseId) -> {
          throw new IllegalStateException("commit");
        };
    TraceSegment mts = mock(TraceSegment.class);
    AppSecRequestContext appSecCtx = mock(AppSecRequestContext.class);
    registerTracerWithActiveRequestContext(mockRequestContext(appSecCtx, mts, brf));

    // when
    boolean res = assertDoesNotThrow(() -> bs.tryCommitBlockingResponse(405, HTML, emptyMap()));

    // then
    assertFalse(res);
    verify(mts, never()).effectivelyBlocked();
    verify(appSecCtx).reportBlockFailure();
  }

  @Test
  void tryCommitBlockingResponseWithoutBlockingResponseFunction() {
    // setup
    TraceSegment mts = mock(TraceSegment.class);
    AppSecRequestContext appSecCtx = mock(AppSecRequestContext.class);
    registerTracerWithActiveRequestContext(mockRequestContext(appSecCtx, mts, null));

    // when
    boolean res = assertDoesNotThrow(() -> bs.tryCommitBlockingResponse(405, HTML, emptyMap()));

    // then
    assertFalse(res);
    verify(mts, never()).effectivelyBlocked();
    verify(appSecCtx).reportBlockFailure();
  }

  @Test
  void tryCommitBlockingResponseWithoutActiveSpan() {
    // setup
    TracerAPI tracerApi = mock(TracerAPI.class);
    AgentTracer.forceRegister(tracerApi);
    when(tracerApi.activeSpan()).thenReturn(null);

    // when
    boolean res = assertDoesNotThrow(() -> bs.tryCommitBlockingResponse(405, HTML, emptyMap()));

    // then
    assertFalse(res);
    verify(tracerApi).activeSpan();
  }

  private static RequestContext mockRequestContext(
      AppSecRequestContext appSecCtx, TraceSegment segment, BlockResponseFunction brf) {
    RequestContext requestContext = mock(RequestContext.class);
    doReturn(appSecCtx).when(requestContext).getData(RequestContextSlot.APPSEC);
    when(requestContext.getTraceSegment()).thenReturn(segment);
    when(requestContext.getBlockResponseFunction()).thenReturn(brf);
    return requestContext;
  }

  /** Registers a tracer whose active span exposes the given request context. */
  private static void registerTracerWithActiveRequestContext(RequestContext requestContext) {
    AgentSpan span = mock(AgentSpan.class);
    when(span.getRequestContext()).thenReturn(requestContext);
    TracerAPI tracer = mock(TracerAPI.class);
    when(tracer.activeSpan()).thenReturn(span);
    AgentTracer.forceRegister(tracer);
  }

  /** Implements only the abstract method, so the default overloads run for real. */
  private static final class TestBlockResponseFunction implements BlockResponseFunction {
    private final boolean committed;
    private int invocations;
    private TraceSegment segment;
    private int statusCode;
    private BlockingContentType templateType;
    private Map<String, String> extraHeaders;
    private String securityResponseId;

    private TestBlockResponseFunction(boolean committed) {
      this.committed = committed;
    }

    @Override
    public boolean tryCommitBlockingResponse(
        TraceSegment segment,
        int statusCode,
        BlockingContentType templateType,
        Map<String, String> extraHeaders,
        String securityResponseId) {
      invocations++;
      this.segment = segment;
      this.statusCode = statusCode;
      this.templateType = templateType;
      this.extraHeaders = extraHeaders;
      this.securityResponseId = securityResponseId;
      return committed;
    }

    private void assertCalledOnceWith(
        TraceSegment segment,
        int statusCode,
        BlockingContentType templateType,
        Map<String, String> extraHeaders) {
      assertEquals(1, invocations);
      assertSame(segment, this.segment);
      assertEquals(statusCode, this.statusCode);
      assertEquals(templateType, this.templateType);
      assertEquals(extraHeaders, this.extraHeaders);
      assertNull(securityResponseId);
    }
  }

  /** Blocks requests published with the {@code blocked.user} user id. */
  private static class BlockingUserListener implements DataListener {
    @Override
    public Priority getPriority() {
      return Priority.DEFAULT;
    }

    @Override
    public void onDataAvailable(
        ChangeableFlow flow,
        AppSecRequestContext reqCtx,
        DataBundle dataBundle,
        GatewayContext gwCtx) {
      if ("blocked.user".equals(dataBundle.get(USER_ID))) {
        flow.setAction(new Flow.Action.RequestBlockingAction(405, HTML));
      }
    }
  }
}
