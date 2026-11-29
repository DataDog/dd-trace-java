package datadog.trace.civisibility.domain;

import static java.util.Collections.emptyList;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.trace.api.Config;
import datadog.trace.api.DDTraceId;
import datadog.trace.api.civisibility.coverage.CoveragePerTestBridge;
import datadog.trace.api.civisibility.coverage.CoverageStore;
import datadog.trace.api.civisibility.coverage.NoOpCoverageStore;
import datadog.trace.api.civisibility.coverage.NoOpProbes;
import datadog.trace.api.civisibility.execution.TestStatus;
import datadog.trace.api.civisibility.telemetry.NoOpMetricCollector;
import datadog.trace.api.civisibility.telemetry.tag.TestFrameworkInstrumentation;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.civisibility.codeowners.NoCodeowners;
import datadog.trace.civisibility.config.ConfigurationErrors;
import datadog.trace.civisibility.coverage.CoverageErrors;
import datadog.trace.civisibility.decorator.TestDecorator;
import datadog.trace.civisibility.source.LinesResolver;
import datadog.trace.civisibility.source.SourcePathResolver;
import datadog.trace.civisibility.test.ExecutionResults;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/**
 * A coverage error, linkage errors included, leaves the test's status and span unchanged, and is
 * named on the test and counted for the module.
 */
class CoverageErrorTest {

  private final ExecutionResults executionResults = new ExecutionResults();
  private final List<AgentSpan> finishedSpans = new ArrayList<>();
  private AgentSpan span;
  private AgentTracer.TracerAPI originalTracer;

  @BeforeEach
  void registerTracer() {
    span = mock(AgentSpan.class);
    AgentTracer.SpanBuilder builder = mock(AgentTracer.SpanBuilder.class, RETURNS_SELF);
    when(builder.start()).thenReturn(span);
    AgentTracer.TracerAPI tracer = mock(AgentTracer.TracerAPI.class);
    when(tracer.buildSpan(anyString(), any())).thenReturn(builder);
    // the test's span stays active until the test ends
    when(tracer.activeSpan()).thenReturn(span);
    originalTracer = AgentTracer.get();
    AgentTracer.forceRegister(tracer);
  }

  @AfterEach
  void restoreTracer() {
    CoveragePerTestBridge.removeThreadLocalCoverageProbes();
    AgentTracer.forceRegister(originalTracer);
  }

  @Test
  void reportErrorLeavesThePassedTestPassedAndIsCounted() {
    CoverageStore store = store();
    when(store.report(any(), any(), anyLong())).thenThrow(new NoClassDefFoundError("injected"));

    TestImpl test = startTest(factoryOf(store));
    assertDoesNotThrow(() -> test.end(null));

    verify(span).finish();
    assertEquals(1, finishedSpans.size());
    verify(span).setTag(Tags.TEST_STATUS, TestStatus.pass);
    verify(span, never()).setTag(Tags.TEST_STATUS, TestStatus.fail);
    verify(span).setTag(Tags.TEST_CODE_COVERAGE_ERROR, NoClassDefFoundError.class.getName());
    assertEquals(1, executionResults.getCoverageErrors());
    // the store whose report failed is discarded, so that its window takes no code of later tests
    verify(store).discard();
  }

  @Test
  void discardErrorOfSkippedTestIsCounted() {
    CoverageStore store = store();
    when(store.reportsSkippedTests()).thenReturn(false);
    doThrow(new AbstractMethodError("injected")).when(store).discard();
    when(span.getTag(Tags.TEST_STATUS)).thenReturn(TestStatus.skip);

    TestImpl test = startTest(factoryOf(store));
    assertDoesNotThrow(() -> test.end(null));

    verify(span).finish();
    verify(span).setTag(Tags.TEST_CODE_COVERAGE_ERROR, AbstractMethodError.class.getName());
    assertEquals(1, executionResults.getCoverageErrors());
  }

  @Test
  void startErrorRunsTheTestWithoutCoverage() {
    CoverageStore.Factory factory = mock(CoverageStore.Factory.class);
    when(factory.create(any())).thenThrow(new ExceptionInInitializerError("injected"));

    TestImpl test = assertDoesNotThrow(() -> startTest(factory));

    assertSame(NoOpCoverageStore.INSTANCE, test.getContext().getCoverageStore());
    verify(span, never()).setTag(eq(Tags.TEST_CODE_COVERAGE_COLLECTOR), anyString());
    verify(span).setTag(Tags.TEST_CODE_COVERAGE_ERROR, ExceptionInInitializerError.class.getName());
    assertDoesNotThrow(() -> test.end(null));
    verify(span).finish();
    assertEquals(1, executionResults.getCoverageErrors());
  }

  @Test
  void storeWhoseStartFailsIsDiscarded() {
    CoverageStore store = mock(CoverageStore.class);
    when(store.getCollectorName()).thenReturn("probes");
    when(store.getProbes()).thenThrow(new InjectedError());

    TestImpl test = startTest(factoryOf(store));

    // its window must not take the code of later tests
    verify(store).discard();
    assertSame(NoOpCoverageStore.INSTANCE, test.getContext().getCoverageStore());
    verify(span, never()).setTag(eq(Tags.TEST_CODE_COVERAGE_COLLECTOR), anyString());
    assertEquals(1, executionResults.getCoverageErrors());
  }

  @Test
  void traceBindingErrorIsCountedAndTheTestStillReports() {
    CoverageStore store = store();
    doThrow(new InjectedError()).when(store).setTestTraceId(any());

    TestImpl test = startTest(factoryOf(store));
    assertDoesNotThrow(() -> test.end(null));

    verify(store).report(any(), any(), anyLong());
    verify(span).setTag(Tags.TEST_CODE_COVERAGE_ERROR, InjectedError.class.getName());
    assertEquals(1, executionResults.getCoverageErrors());
  }

  @Test
  void errorWhenTheTestFinishesIsCountedAndTheTestStillReports() {
    CoverageStore store = store();
    doThrow(new InjectedError()).when(store).stopCreditingOtherThreads();

    TestImpl test = startTest(factoryOf(store));
    assertDoesNotThrow(test::stopCreditingOtherThreads);
    assertDoesNotThrow(() -> test.end(null));

    InOrder order = inOrder(store);
    order.verify(store).stopCreditingOtherThreads();
    order.verify(store).report(any(), any(), anyLong());
    verify(span).setTag(Tags.TEST_CODE_COVERAGE_ERROR, InjectedError.class.getName());
    assertEquals(1, executionResults.getCoverageErrors());
  }

  @Test
  void errorsOfEveryTestAreCounted() {
    CoverageStore store = store();
    when(store.report(any(), any(), anyLong())).thenThrow(new NoClassDefFoundError("injected"));
    CoverageStore.Factory factory = factoryOf(store);

    startTest(factory).end(null);
    startTest(factory).end(null);

    assertEquals(2, executionResults.getCoverageErrors());
  }

  @Test
  void onlyTheFirstErrorOfEachClassIsLogged() {
    assertTrue(CoverageErrors.log("report code coverage", "test", new FirstLoggedError()));
    assertFalse(CoverageErrors.log("report code coverage", "test", new FirstLoggedError()));
    assertTrue(CoverageErrors.log("report code coverage", "test", new SecondLoggedError()));
  }

  private static CoverageStore store() {
    CoverageStore store = mock(CoverageStore.class);
    when(store.getProbes()).thenReturn(NoOpProbes.INSTANCE);
    when(store.getCollectorName()).thenReturn("probes");
    return store;
  }

  private static CoverageStore.Factory factoryOf(CoverageStore store) {
    CoverageStore.Factory factory = mock(CoverageStore.Factory.class);
    when(factory.create(any())).thenReturn(store);
    return factory;
  }

  private TestImpl startTest(CoverageStore.Factory coverageStoreFactory) {
    AgentSpanContext context = mock(AgentSpanContext.class);
    when(context.getTraceId()).thenReturn(DDTraceId.ONE);
    TestDecorator decorator = mock(TestDecorator.class);
    when(decorator.component()).thenReturn("junit");
    return new TestImpl(
        context,
        1L,
        "module",
        "Suite",
        "test",
        null,
        null,
        false,
        null,
        null,
        null,
        InstrumentationType.BUILD,
        TestFrameworkInstrumentation.JUNIT5,
        mock(Config.class),
        NoOpMetricCollector.INSTANCE,
        decorator,
        mock(SourcePathResolver.class),
        mock(LinesResolver.class),
        NoCodeowners.INSTANCE,
        coverageStoreFactory,
        executionResults,
        ConfigurationErrors.NONE,
        emptyList(),
        finishedSpans::add);
  }

  private static final class InjectedError extends Error {}

  private static final class FirstLoggedError extends Error {}

  private static final class SecondLoggedError extends Error {}
}
