package datadog.trace.instrumentation.testng.execution;

import static java.lang.reflect.Proxy.newProxyInstance;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.config.TestSourceData;
import datadog.trace.api.civisibility.events.TestSuiteDescriptor;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.api.civisibility.execution.TestExecutionTracker;
import datadog.trace.api.civisibility.execution.TestStatus;
import datadog.trace.civisibility.config.ExecutionsByDuration;
import datadog.trace.civisibility.events.NoOpTestEventsHandler;
import datadog.trace.civisibility.execution.EarlyFlakeDetection;
import datadog.trace.instrumentation.testng.TestEventsHandlerHolder;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testng.ITestResult;

class RetryAnalyzerTest {

  private static final class CountingEfdHandler
      extends NoOpTestEventsHandler<TestSuiteDescriptor, ITestResult> {
    private final boolean suppressFailures;
    final AtomicInteger policyRequests = new AtomicInteger();

    CountingEfdHandler(boolean suppressFailures) {
      this.suppressFailures = suppressFailures;
    }

    @Override
    public TestExecutionPolicy executionPolicy(
        TestIdentifier test, TestSourceData source, Collection<String> tags) {
      policyRequests.incrementAndGet();
      return new EarlyFlakeDetection(
          singletonList(new ExecutionsByDuration(Long.MAX_VALUE, 2)), suppressFailures);
    }
  }

  private static ITestResult testResult(String testName, Object... parameters) {
    return (ITestResult)
        newProxyInstance(
            ITestResult.class.getClassLoader(),
            new Class<?>[] {ITestResult.class},
            (proxy, method, args) -> {
              switch (method.getName()) {
                case "getInstanceName":
                  return "org.example.TestSuite";
                case "getName":
                  return testName;
                case "getParameters":
                  return parameters;
                default:
                  return null;
              }
            });
  }

  @Test
  void reusedAnalyzerClaimsSeparatePoliciesForDistinctParameterizedRows() {
    CountingEfdHandler handler = new CountingEfdHandler(false);
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER = handler;
    try {
      RetryAnalyzer sharedAnalyzer = new RetryAnalyzer();

      ITestResult firstRow = testResult("test_dp", "first");
      sharedAnalyzer.createExecutionPolicy(firstRow);
      TestExecutionTracker firstTracker = sharedAnalyzer.getExecutionTracker();
      assertTrue(sharedAnalyzer.retry(firstRow));
      sharedAnalyzer.finishAttempt();

      ITestResult secondRow = testResult("test_dp", "second");
      sharedAnalyzer.createExecutionPolicy(secondRow);
      TestExecutionTracker secondTracker = sharedAnalyzer.getExecutionTracker();
      assertTrue(sharedAnalyzer.retry(secondRow));
      sharedAnalyzer.finishAttempt();

      assertEquals(2, handler.policyRequests.get());
      assertNotSame(firstTracker, secondTracker);
    } finally {
      TestEventsHandlerHolder.stop();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void separateAnalyzersShareSinglePolicyClaimForRepeatedTestIdentity(boolean quarantined) {
    CountingEfdHandler handler = new CountingEfdHandler(quarantined);
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER = handler;
    try {
      ITestResult firstRepetition = testResult("test_repeated");
      RetryAnalyzer firstAnalyzer = new RetryAnalyzer();
      firstAnalyzer.createExecutionPolicy(firstRepetition);
      assertTrue(firstAnalyzer.retry(firstRepetition));
      firstAnalyzer.finishAttempt();

      ITestResult secondRepetition = testResult("test_repeated");
      RetryAnalyzer secondAnalyzer = new RetryAnalyzer();
      secondAnalyzer.createExecutionPolicy(secondRepetition);
      assertFalse(secondAnalyzer.retry(secondRepetition));
      TestExecutionTracker.ExecutionOutcome secondOutcome =
          secondAnalyzer.getExecutionTracker().registerExecution(TestStatus.fail, 0L);
      secondAnalyzer.finishAttempt();

      assertEquals(1, handler.policyRequests.get());
      assertEquals(quarantined, secondOutcome.failureSuppressed());
      assertTrue(secondOutcome.lastExecution());
      assertEquals(quarantined ? TestStatus.pass : TestStatus.fail, secondOutcome.finalStatus());
    } finally {
      TestEventsHandlerHolder.stop();
    }
  }
}
