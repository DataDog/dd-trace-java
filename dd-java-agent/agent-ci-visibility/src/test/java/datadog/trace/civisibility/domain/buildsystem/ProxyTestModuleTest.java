package datadog.trace.civisibility.domain.buildsystem;

import static datadog.trace.api.civisibility.config.TestSourceData.UNKNOWN;
import static datadog.trace.api.civisibility.execution.TestStatus.fail;
import static java.util.Collections.emptyList;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.trace.api.Config;
import datadog.trace.api.DDTraceId;
import datadog.trace.api.civisibility.CiVisibilityExecutionConfig;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.coverage.CoverageStore;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.api.civisibility.telemetry.CiVisibilityMetricCollector;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.civisibility.codeowners.Codeowners;
import datadog.trace.civisibility.config.DynamicAutoTestRetrySettings;
import datadog.trace.civisibility.config.EarlyFlakeDetectionSettings;
import datadog.trace.civisibility.config.ExecutionSettings;
import datadog.trace.civisibility.config.TestManagementSettings;
import datadog.trace.civisibility.coverage.report.child.ChildProcessCoverageReporter;
import datadog.trace.civisibility.decorator.TestDecorator;
import datadog.trace.civisibility.ipc.SignalClient;
import datadog.trace.civisibility.source.LinesResolver;
import datadog.trace.civisibility.source.SourcePathResolver;
import datadog.trace.civisibility.test.ExecutionStrategy;
import org.junit.jupiter.api.Test;

class ProxyTestModuleTest {

  @Test
  void testTotalRetriesLimitIsAppliedAcrossTestCases() {
    ExecutionSettings executionSettings = mock(ExecutionSettings.class);
    when(executionSettings.getEarlyFlakeDetectionSettings())
        .thenReturn(EarlyFlakeDetectionSettings.DEFAULT);
    when(executionSettings.getDynamicAutoTestRetrySettings())
        .thenReturn(DynamicAutoTestRetrySettings.DEFAULT);
    when(executionSettings.getTestManagementSettings()).thenReturn(TestManagementSettings.DEFAULT);
    when(executionSettings.isFlakyTestRetriesEnabled()).thenReturn(true);

    Config config = mock(Config.class);

    CiVisibilityExecutionConfig ciVisibilityExecution = mock(CiVisibilityExecutionConfig.class);

    when(config.getCiVisibilityExecutionConfig()).thenReturn(ciVisibilityExecution);
    // this counts all executions of a test case (first attempt is counted too)
    when(ciVisibilityExecution.flakyRetryCount()).thenReturn(2);
    // this counts retries across all tests (first attempt is not a retry, so it is not counted)
    when(ciVisibilityExecution.totalFlakyRetryCount()).thenReturn(2);

    ExecutionStrategy executionStrategy =
        new ExecutionStrategy(
            config, executionSettings, mock(SourcePathResolver.class), mock(LinesResolver.class));

    DDTraceId traceId = mock(DDTraceId.class);
    when(traceId.toLong()).thenReturn(123L);

    AgentSpanContext moduleSpanContext = mock(AgentSpanContext.class);
    when(moduleSpanContext.getSpanId()).thenReturn(456L);
    when(moduleSpanContext.getTraceId()).thenReturn(traceId);

    // given
    ProxyTestModule proxyTestModule =
        new ProxyTestModule(
            moduleSpanContext,
            "test-module",
            executionStrategy,
            config,
            mock(CiVisibilityMetricCollector.class),
            mock(TestDecorator.class),
            mock(SourcePathResolver.class),
            mock(Codeowners.class),
            mock(LinesResolver.class),
            mock(CoverageStore.Factory.class),
            mock(ChildProcessCoverageReporter.class),
            new SignalClient.Factory(null, config),
            emptyList());

    // when
    TestExecutionPolicy retryPolicy1 =
        proxyTestModule.executionPolicy(
            new TestIdentifier("suite", "test-1", null), UNKNOWN, emptyList());

    // then
    assertNotNull(retryPolicy1.registerExecution(fail, 1L)); // 1st test execution
    assertTrue(retryPolicy1.applicable());
    // 2nd test execution, 1st retry globally
    assertNotNull(retryPolicy1.registerExecution(fail, 1L));
    // asking for 3rd test execution - local limit reached
    assertFalse(retryPolicy1.applicable());

    // when
    TestExecutionPolicy retryPolicy2 =
        proxyTestModule.executionPolicy(
            new TestIdentifier("suite", "test-2", null), UNKNOWN, emptyList());

    // then
    assertNotNull(retryPolicy2.registerExecution(fail, 1L)); // 1st test execution
    assertTrue(retryPolicy2.applicable());
    // 2nd test execution, 1st retry globally
    assertNotNull(retryPolicy2.registerExecution(fail, 1L));
    // asking for 3rd test execution - local limit reached
    assertFalse(retryPolicy2.applicable());

    // when
    TestExecutionPolicy retryPolicy3 =
        proxyTestModule.executionPolicy(
            new TestIdentifier("suite", "test-3", null), UNKNOWN, emptyList());

    // then
    assertNotNull(retryPolicy3.registerExecution(fail, 1L)); // 1st test execution
    // asking for 3rd retry globally - global limit reached
    assertFalse(retryPolicy3.applicable());
  }
}
