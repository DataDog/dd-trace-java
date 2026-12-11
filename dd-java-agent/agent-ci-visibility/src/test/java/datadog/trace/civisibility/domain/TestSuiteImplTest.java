package datadog.trace.civisibility.domain;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import datadog.trace.api.Config;
import datadog.trace.api.DDSpanTypes;
import datadog.trace.api.DDTraceId;
import datadog.trace.api.civisibility.coverage.CoverageStore;
import datadog.trace.api.civisibility.coverage.NoOpCoverageStore;
import datadog.trace.api.civisibility.telemetry.tag.TestFrameworkInstrumentation;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.civisibility.codeowners.NoCodeowners;
import datadog.trace.civisibility.config.ConfigurationErrors;
import datadog.trace.civisibility.decorator.TestDecoratorImpl;
import datadog.trace.civisibility.source.LinesResolver;
import datadog.trace.civisibility.source.SourcePathResolver;
import datadog.trace.civisibility.telemetry.CiVisibilityMetricCollectorImpl;
import datadog.trace.civisibility.test.ExecutionResults;
import datadog.trace.core.DDSpan;
import java.util.List;
import org.junit.jupiter.api.Test;

class TestSuiteImplTest extends AbstractSpanWriterTest {
  @Test
  void testSuiteSpanIsGeneratedAndTagsPopulated() throws Exception {
    // setup
    TestSuiteImpl testSuite = givenATestSuite();
    // when
    testSuite.end(null);
    // then
    List<List<DDSpan>> traces = assertTraces(1);
    List<DDSpan> trace = traces.get(0);
    assertEquals(1, trace.size());
    DDSpan suiteSpan = trace.get(0);
    assertSpan(suiteSpan, DDSpanTypes.TEST_SUITE_END);
    assertEquals(
        "[\"@global-owner1\",\"@global-owner2\"]",
        stringTag(suiteSpan, Tags.TEST_CODEOWNERS)
    );
    assertEquals(10, suiteSpan.getTag(Tags.TEST_SOURCE_START));
    assertEquals(20, suiteSpan.getTag(Tags.TEST_SOURCE_END));
  }

  private static final class MyClass {
  }

  private static TestSuiteImpl givenATestSuite() {
    return givenATestSuite(new NoOpCoverageStore.Factory());
  }

  private static TestSuiteImpl givenATestSuite(CoverageStore.Factory coverageStoreFactory) {
    DDTraceId traceId = mock(DDTraceId.class);
    when(traceId.toLong()).thenReturn(123L);

    AgentSpanContext moduleSpanContext = mock(AgentSpanContext.class);
    when(moduleSpanContext.getSpanId()).thenReturn(456L);
    when(moduleSpanContext.getTraceId()).thenReturn(traceId);

    TestFrameworkInstrumentation testFramework = TestFrameworkInstrumentation.OTHER;
    Config config = Config.get();
    CiVisibilityMetricCollectorImpl metricCollector = mock(CiVisibilityMetricCollectorImpl.class);
    ExecutionResults executionResults = mock(ExecutionResults.class);
    TestDecoratorImpl testDecorator =
        new TestDecoratorImpl("component", "session-name", "test-command", emptyMap());

    LinesResolver linesResolver = mock(LinesResolver.class);
    LinesResolver.Lines classLines = new LinesResolver.Lines(10, 20);
    when(linesResolver.getClassLines(MyClass.class)).thenReturn(classLines);

    SourcePathResolver resolver = mock(SourcePathResolver.class);
    when(resolver.getSourcePaths(MyClass.class)).thenReturn(singletonList("MyClass.java"));

    NoCodeowners codeowners = mock(NoCodeowners.class);
    when(codeowners.getOwners("MyClass.java")).thenReturn(
        asList("@global-owner1", "@global-owner2")
    );

    return new TestSuiteImpl(
        moduleSpanContext,
        "moduleName",
        "suiteName",
        "",
        false,
        MyClass.class,
        null,
        false,
        InstrumentationType.BUILD,
        testFramework,
        config,
        metricCollector,
        testDecorator,
        resolver,
        codeowners,
        linesResolver,
        coverageStoreFactory,
        executionResults,
        ConfigurationErrors.NONE,
        emptyList(),
        SpanTagsPropagator.NOOP_PROPAGATOR
    );
  }
}
