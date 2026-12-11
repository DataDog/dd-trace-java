package datadog.trace.civisibility.domain.headless;

import static datadog.trace.api.civisibility.telemetry.CiVisibilityCountMetric.DYNAMIC_ATR_RETRIES_ENABLED;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.trace.api.Config;
import datadog.trace.api.DDSpanTypes;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.api.civisibility.CiVisibilityConfig;
import datadog.trace.api.civisibility.CiVisibilityExecutionConfig;
import datadog.trace.api.civisibility.coverage.CoverageStore;
import datadog.trace.api.civisibility.telemetry.CiVisibilityMetricCollector;
import datadog.trace.api.civisibility.telemetry.TagValue;
import datadog.trace.api.civisibility.telemetry.tag.HasCustomBuckets;
import datadog.trace.api.civisibility.telemetry.tag.Provider;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.civisibility.codeowners.Codeowners;
import datadog.trace.civisibility.config.ConfigurationErrors;
import datadog.trace.civisibility.config.DynamicAutoTestRetrySettings;
import datadog.trace.civisibility.config.EarlyFlakeDetectionSettings;
import datadog.trace.civisibility.config.ExecutionSettings;
import datadog.trace.civisibility.config.ExecutionsByDuration;
import datadog.trace.civisibility.config.TestManagementSettings;
import datadog.trace.civisibility.decorator.TestDecorator;
import datadog.trace.civisibility.domain.AbstractSpanWriterTest;
import datadog.trace.civisibility.source.LinesResolver;
import datadog.trace.civisibility.source.SourcePathResolver;
import datadog.trace.civisibility.test.ExecutionStrategy;
import datadog.trace.core.DDSpan;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class HeadlessTestSessionTest extends AbstractSpanWriterTest {

  @Test
  void testTagsArePropagatedCorrectly() throws Exception {
    // setup
    HeadlessTestSession session = givenAHeadlessTestSession();
    HeadlessTestModule module = session.testModuleStart("module-name", null);

    // when
    module.end(null);
    session.end(null);

    // then
    List<List<DDSpan>> traces = assertTraces(1);
    List<DDSpan> trace = traces.get(0);
    assertEquals(2, trace.size());
    DDSpan sessionSpan = trace.get(0);
    assertSpan(sessionSpan, DDSpanTypes.TEST_SESSION_END);
    assertEquals(true, sessionSpan.getTag(Tags.TEST_TEST_MANAGEMENT_ENABLED));
    assertSpan(trace.get(1), DDSpanTypes.TEST_MODULE_END);
  }

  @TableTest({
    "scenario        | customBuckets   | backendExecutions | expectedTag",
    "custom buckets  | [5, 4, 3, 2, 1] |                   | TRUE       ",
    "backend buckets |                 | 1                 |            "
  })
  void recordsDynamicAtrTelemetry(
      List<Integer> customBuckets, Integer backendExecutions, HasCustomBuckets expectedTag) {
    // setup
    List<ExecutionsByDuration> backendBuckets =
        backendExecutions != null
            ? singletonList(new ExecutionsByDuration(Long.MAX_VALUE, backendExecutions))
            : emptyList();
    CiVisibilityMetricCollector metricCollector = mock(CiVisibilityMetricCollector.class);
    DynamicAutoTestRetrySettings settings =
        DynamicAutoTestRetrySettings.create(true, customBuckets, backendBuckets);

    // when
    givenAHeadlessTestSession(settings, metricCollector);

    // then
    verify(metricCollector).add(DYNAMIC_ATR_RETRIES_ENABLED, 1, new TagValue[] {expectedTag});
  }

  @Test
  void doesNotRecordDynamicAtrTelemetryWhenDisabled() {
    // setup
    CiVisibilityMetricCollector metricCollector = mock(CiVisibilityMetricCollector.class);

    // when
    givenAHeadlessTestSession(DynamicAutoTestRetrySettings.DEFAULT, metricCollector);

    // then
    verify(metricCollector, never()).add(eq(DYNAMIC_ATR_RETRIES_ENABLED), anyLong(), any());
  }

  private static HeadlessTestSession givenAHeadlessTestSession() {
    return givenAHeadlessTestSession(
        DynamicAutoTestRetrySettings.DEFAULT, mock(CiVisibilityMetricCollector.class));
  }

  private static HeadlessTestSession givenAHeadlessTestSession(
      DynamicAutoTestRetrySettings dynamicAtrSettings,
      CiVisibilityMetricCollector metricCollector) {
    Config config = mock(Config.class);
    when(config.getCiVisibilityConfig()).thenReturn(mock(CiVisibilityConfig.class));
    when(config.getCiVisibilityExecutionConfig())
        .thenReturn(mock(CiVisibilityExecutionConfig.class));
    when(config.getIdGenerationStrategy()).thenReturn(IdGenerationStrategy.fromName("SEQUENTIAL"));

    ExecutionSettings executionSettings = mock(ExecutionSettings.class);
    when(executionSettings.getConfigurationErrors()).thenReturn(ConfigurationErrors.NONE);
    when(executionSettings.getEarlyFlakeDetectionSettings())
        .thenReturn(EarlyFlakeDetectionSettings.DEFAULT);
    when(executionSettings.getDynamicAutoTestRetrySettings()).thenReturn(dynamicAtrSettings);
    when(executionSettings.getTestManagementSettings())
        .thenReturn(new TestManagementSettings(true, 10));

    ExecutionStrategy executionStrategy =
        new ExecutionStrategy(
            config, executionSettings, mock(SourcePathResolver.class), mock(LinesResolver.class));

    return new HeadlessTestSession(
        "project-name",
        null,
        Provider.UNSUPPORTED,
        config,
        metricCollector,
        mock(TestDecorator.class),
        mock(SourcePathResolver.class),
        mock(Codeowners.class),
        mock(LinesResolver.class),
        mock(CoverageStore.Factory.class),
        executionStrategy,
        emptyList());
  }
}
