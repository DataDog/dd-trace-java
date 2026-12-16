package com.datadog.iast;

import static datadog.trace.api.iast.IastContext.Mode.GLOBAL;
import static datadog.trace.test.junit.utils.context.LegacyContextTestingExtension.registerContextManager;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.datadog.iast.overhead.Operation;
import com.datadog.iast.overhead.OverheadController;
import datadog.context.ContextManager;
import datadog.trace.api.Config;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.api.iast.IastContext;
import datadog.trace.api.internal.TraceSegment;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import datadog.trace.test.util.DDJavaSpecification;
import datadog.trace.util.stacktrace.StackWalker;
import datadog.trace.util.stacktrace.StackWalkerFactory;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * JUnit counterpart of the Spock {@code IastModuleImplTestBase}: wires an IAST request context, a
 * stubbed tracer and span, and the {@link Dependencies} used to build IAST modules.
 */
@ExtendWith(LegacyContextTestingExtension.class)
public abstract class IastModuleImplJavaTestBase extends DDJavaSpecification {

  protected static final AgentTracer.TracerAPI ORIGINAL_TRACER = AgentTracer.get();

  /** Provider registered before the test class ran, restored after each test. */
  protected static IastContext.Provider originalContextProvider;

  protected IastContext.Provider contextProvider;

  protected IastRequestContext ctx;

  protected TraceSegment traceSegment;

  protected RequestContext reqCtx;

  protected AgentSpan span;

  protected AgentTracer.TracerAPI tracer;

  protected Reporter reporter;

  protected OverheadController overheadController;

  protected StackWalker stackWalker;

  protected Dependencies dependencies;

  /** Keeps tainted values strongly reachable for the duration of a test. */
  protected List<Object> objectHolder;

  @BeforeAll
  static void saveOriginalContextProvider() throws ReflectiveOperationException {
    // the registered provider is only reachable through its private static field
    Field instance = IastContext.Provider.class.getDeclaredField("INSTANCE");
    instance.setAccessible(true);
    originalContextProvider = (IastContext.Provider) instance.get(null);
  }

  @BeforeEach
  void setupIastModule() {
    contextProvider = buildIastContextProvider();
    ctx = buildIastRequestContext();
    traceSegment = buildTraceSegment();
    reqCtx = buildRequestContext();
    span = buildAgentSpan();
    tracer = buildAgentTracer();
    reporter = buildReporter();
    overheadController = buildOverheadController();
    stackWalker = StackWalkerFactory.INSTANCE;

    dependencies =
        new Dependencies(Config.get(), reporter, overheadController, stackWalker, contextProvider);
    objectHolder = new ArrayList<>();

    AgentTracer.forceRegister(tracer);
    IastContext.Provider.register(contextProvider);
  }

  @AfterEach
  void cleanupIastModule() {
    contextProvider.releaseRequestContext(ctx);

    AgentTracer.forceRegister(ORIGINAL_TRACER);
    IastContext.Provider.register(originalContextProvider);
  }

  protected IastContext.Provider buildIastContextProvider() {
    return Config.get().getIastContextMode() == GLOBAL
        ? new IastGlobalContext.Provider()
        : new IastRequestContext.Provider();
  }

  protected IastRequestContext buildIastRequestContext() {
    return (IastRequestContext) contextProvider.buildRequestContext();
  }

  protected TraceSegment buildTraceSegment() {
    return mock(TraceSegment.class);
  }

  protected RequestContext buildRequestContext() {
    RequestContext requestContext = mock(RequestContext.class);
    when(requestContext.getData(RequestContextSlot.IAST)).thenReturn(ctx);
    when(requestContext.getTraceSegment()).thenReturn(traceSegment);
    return requestContext;
  }

  protected AgentSpan buildAgentSpan() {
    AgentSpan agentSpan = mock(AgentSpan.class);
    when(agentSpan.getSpanId()).thenReturn(123456L);
    when(agentSpan.getRequestContext()).thenReturn(reqCtx);
    return agentSpan;
  }

  protected AgentTracer.TracerAPI buildAgentTracer() {
    AgentTracer.TracerAPI tracerApi = mock(AgentTracer.TracerAPI.class);
    when(span.get(any())).thenCallRealMethod();
    when(registerContextManager(mock(ContextManager.class)).current()).thenReturn(span);
    when(tracerApi.getTraceSegment()).thenReturn(traceSegment);
    return tracerApi;
  }

  protected Reporter buildReporter() {
    return mock(Reporter.class);
  }

  protected OverheadController buildOverheadController() {
    OverheadController controller = mock(OverheadController.class);
    when(controller.acquireRequest()).thenReturn(true);
    when(controller.consumeQuota(any(Operation.class), any())).thenReturn(true);
    when(controller.consumeQuota(any(Operation.class), any(), any())).thenReturn(true);
    return controller;
  }
}
