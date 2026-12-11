package datadog.trace.civisibility.domain.manualapi;

import static java.util.Collections.emptyMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.trace.api.Config;
import datadog.trace.api.DDSpanTypes;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.api.civisibility.CiVisibilityConfig;
import datadog.trace.api.civisibility.CiVisibilityExecutionConfig;
import datadog.trace.api.civisibility.DDTest;
import datadog.trace.api.civisibility.coverage.NoOpCoverageStore;
import datadog.trace.api.civisibility.telemetry.CiVisibilityMetricCollector;
import datadog.trace.api.civisibility.telemetry.tag.Provider;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.civisibility.codeowners.Codeowners;
import datadog.trace.civisibility.decorator.TestDecoratorImpl;
import datadog.trace.civisibility.domain.AbstractSpanWriterTest;
import datadog.trace.civisibility.source.LinesResolver;
import datadog.trace.civisibility.source.SourcePathResolver;
import datadog.trace.core.DDSpan;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ManualApiTest extends AbstractSpanWriterTest {

  @Test
  void testFrameworkTagIsSetOnSuiteTestModuleAndSessionWithComponentInfo() {
    // setup
    String component = "my-custom-framework";
    ManualApiTestSession session = givenAManualApiSession(component);
    ManualApiTestModule module = session.testModuleStart("module-name", null);
    ManualApiTestSuite suite = module.testSuiteStart("suite-name", null, null, false);
    DDTest test = suite.testStart("test-name", null, null);

    // when
    test.end(null);
    suite.end(null);
    module.end(null);
    session.end(null);

    // then
    List<List<DDSpan>> traces = new ArrayList<>(testWriter);
    assertEquals(2, traces.size());

    List<DDSpan> allSpans = new ArrayList<>();
    for (List<DDSpan> trace : traces) {
      allSpans.addAll(trace);
    }
    DDSpan sessionSpan = findSpan(allSpans, DDSpanTypes.TEST_SESSION_END);
    DDSpan moduleSpan = findSpan(allSpans, DDSpanTypes.TEST_MODULE_END);
    DDSpan suiteSpan = findSpan(allSpans, DDSpanTypes.TEST_SUITE_END);
    DDSpan testSpan = findSpan(allSpans, DDSpanTypes.TEST);

    assertNotNull(sessionSpan);
    assertNotNull(moduleSpan);
    assertNotNull(suiteSpan);
    assertNotNull(testSpan);

    assertEquals(component, sessionSpan.getTag(Tags.TEST_FRAMEWORK));
    assertEquals(component, moduleSpan.getTag(Tags.TEST_FRAMEWORK));
    assertEquals(component, suiteSpan.getTag(Tags.TEST_FRAMEWORK));
    assertEquals(component, testSpan.getTag(Tags.TEST_FRAMEWORK));
  }

  private static DDSpan findSpan(List<DDSpan> spans, String spanType) {
    for (DDSpan span : spans) {
      if (spanType.equals(span.getSpanType())) {
        return span;
      }
    }
    return null;
  }

  private static ManualApiTestSession givenAManualApiSession(String component) {
    Config config = mock(Config.class);
    when(config.getCiVisibilityConfig()).thenReturn(mock(CiVisibilityConfig.class));
    when(config.getCiVisibilityExecutionConfig())
        .thenReturn(mock(CiVisibilityExecutionConfig.class));
    when(config.getIdGenerationStrategy()).thenReturn(IdGenerationStrategy.fromName("SEQUENTIAL"));

    return new ManualApiTestSession(
        "project-name",
        null,
        Provider.UNSUPPORTED,
        config,
        mock(CiVisibilityMetricCollector.class),
        new TestDecoratorImpl(component, "session-name", "test-command", emptyMap()),
        mock(SourcePathResolver.class),
        mock(Codeowners.class),
        mock(LinesResolver.class),
        new NoOpCoverageStore.Factory());
  }
}
