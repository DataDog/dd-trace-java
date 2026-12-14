package datadog.trace.civisibility.domain;

import static java.util.Collections.emptyMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.trace.api.Config;
import datadog.trace.api.DDSpanId;
import datadog.trace.api.DDSpanTypes;
import datadog.trace.api.DDTraceId;
import datadog.trace.api.civisibility.config.LibraryCapability;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.coverage.CoverageProbes;
import datadog.trace.api.civisibility.coverage.CoverageStore;
import datadog.trace.api.civisibility.coverage.NoOpCoverageStore;
import datadog.trace.api.civisibility.telemetry.tag.TestFrameworkInstrumentation;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.civisibility.codeowners.Codeowners;
import datadog.trace.civisibility.codeowners.NoCodeowners;
import datadog.trace.civisibility.config.ConfigurationErrors;
import datadog.trace.civisibility.decorator.TestDecoratorImpl;
import datadog.trace.civisibility.source.LinesResolver;
import datadog.trace.civisibility.source.NoOpSourcePathResolver;
import datadog.trace.civisibility.telemetry.CiVisibilityMetricCollectorImpl;
import datadog.trace.civisibility.test.ExecutionResults;
import datadog.trace.core.DDSpan;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class TestImplTest extends AbstractSpanWriterTest {

  private static final List<LibraryCapability> LIBRARY_CAPABILITIES =
      Arrays.asList(
          LibraryCapability.TIA,
          LibraryCapability.EFD,
          LibraryCapability.QUARANTINE,
          LibraryCapability.DISABLED,
          LibraryCapability.ATTEMPT_TO_FIX);

  @Test
  void testSpanIsGeneratedAndTagsPopulated() throws Exception {
    // setup
    TestImpl test = givenATest();

    // when
    test.end(null);

    // then
    List<List<DDSpan>> traces = assertTraces(1);
    List<DDSpan> trace = traces.get(0);
    assertEquals(1, trace.size());
    DDSpan testSpan = trace.get(0);
    assertEquals(DDSpanId.ZERO, testSpan.getParentId());
    assertSpan(testSpan, DDSpanTypes.TEST);
    for (LibraryCapability capability : LIBRARY_CAPABILITIES) {
      assertEquals(capability.getVersion(), stringTag(testSpan, capability.asTag()));
    }
  }

  @Test
  void testOutstandingOperationSpansAreClosed() throws Exception {
    // setup
    TestImpl test = givenATest();

    // given operation that is started, but not closed
    AgentTracer.activateSpan(AgentTracer.get().startSpan("instrumentation", "span"));

    // when
    test.end(null);

    // then
    List<List<DDSpan>> traces = assertTraces(1);
    List<DDSpan> trace = traces.get(0);
    assertEquals(2, trace.size());
    DDSpan testSpan = trace.get(0);
    assertEquals(DDSpanId.ZERO, testSpan.getParentId());
    assertSpan(testSpan, DDSpanTypes.TEST);
    DDSpan operationSpan = trace.get(1);
    assertEquals(testSpan.getSpanId(), operationSpan.getParentId());
    assertSpan(operationSpan, null);
  }

  @Test
  void testCoverageIsNotReportedIfTestWasSkipped() {
    // setup
    CoverageProbes coverageProbes = mock(CoverageProbes.class);

    CoverageStore coverageStore = mock(CoverageStore.class);
    when(coverageStore.getProbes()).thenReturn(coverageProbes);

    CoverageStore.Factory coverageStoreFactory = mock(CoverageStore.Factory.class);
    when(coverageStoreFactory.create(any(TestIdentifier.class))).thenReturn(coverageStore);

    TestImpl test = givenATest(coverageStoreFactory);

    // when
    test.setSkipReason("skipped");
    test.end(null);

    // then
    verify(coverageStore, never()).report(any(), any(), anyLong());
  }

  private static TestImpl givenATest() {
    return givenATest(new NoOpCoverageStore.Factory());
  }

  private static TestImpl givenATest(CoverageStore.Factory coverageStoreFactory) {
    DDTraceId traceId = mock(DDTraceId.class);
    when(traceId.toLong()).thenReturn(123L);

    AgentSpanContext moduleSpanContext = mock(AgentSpanContext.class);
    when(moduleSpanContext.getSpanId()).thenReturn(456L);
    when(moduleSpanContext.getTraceId()).thenReturn(traceId);
    long suiteId = 789;

    TestFrameworkInstrumentation testFramework = TestFrameworkInstrumentation.OTHER;
    Config config = Config.get();
    CiVisibilityMetricCollectorImpl metricCollector = mock(CiVisibilityMetricCollectorImpl.class);
    ExecutionResults executionResults = mock(ExecutionResults.class);
    TestDecoratorImpl testDecorator =
        new TestDecoratorImpl("component", "session-name", "test-command", emptyMap());

    LinesResolver linesResolver = mock(LinesResolver.class);
    when(linesResolver.getMethodLines(any(Method.class))).thenReturn(LinesResolver.Lines.EMPTY);

    Codeowners codeowners = NoCodeowners.INSTANCE;

    return new TestImpl(
        moduleSpanContext,
        suiteId,
        "moduleName",
        "suiteName",
        "testName",
        "testParameters",
        null,
        false,
        null,
        null,
        null,
        InstrumentationType.BUILD,
        testFramework,
        config,
        metricCollector,
        testDecorator,
        NoOpSourcePathResolver.INSTANCE,
        linesResolver,
        codeowners,
        coverageStoreFactory,
        executionResults,
        ConfigurationErrors.NONE,
        LIBRARY_CAPABILITIES,
        SpanTagsPropagator.NOOP_PROPAGATOR);
  }
}
