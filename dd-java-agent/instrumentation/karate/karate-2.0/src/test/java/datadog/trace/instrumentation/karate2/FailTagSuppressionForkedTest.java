package datadog.trace.instrumentation.karate2;

import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_ENABLED;
import static org.example.KarateReports.OUTPUT_DIRECTORY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.DisableTestTrace;
import datadog.trace.api.civisibility.InstrumentationBridge;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.config.TestSourceData;
import datadog.trace.api.civisibility.events.TestDescriptor;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.api.civisibility.execution.TestExecutionTracker;
import datadog.trace.api.civisibility.execution.TestStatus;
import datadog.trace.civisibility.config.ExecutionsByDuration;
import datadog.trace.civisibility.events.NoOpTestEventsHandler;
import datadog.trace.civisibility.execution.EarlyFlakeDetection;
import datadog.trace.test.junit.utils.config.WithConfig;
import io.karatelabs.common.Resource;
import io.karatelabs.core.FeatureRuntime;
import io.karatelabs.core.KarateJs;
import io.karatelabs.core.Runner;
import io.karatelabs.core.ScenarioResult;
import io.karatelabs.core.ScenarioRuntime;
import io.karatelabs.core.Suite;
import io.karatelabs.core.SuiteResult;
import io.karatelabs.gherkin.Feature;
import io.karatelabs.gherkin.Scenario;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.example.Flaky;
import org.example.TestFailTagRetryDoesNotAbortSuiteKarate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

@DisableTestTrace(reason = "only track the Karate scenario")
@WithConfig(key = CIVISIBILITY_ENABLED, value = "true")
class FailTagSuppressionForkedTest extends AbstractInstrumentationTest {
  @AfterEach
  void stopHandler() {
    TestEventsHandlerHolder.stop();
  }

  private static List<TestStatus> registerEfdHandler(
      List<TestExecutionTracker.ExecutionOutcome> outcomes) {
    InstrumentationBridge.registerTestEventsHandlerFactory(new NoOpTestEventsHandler.Factory());
    List<TestStatus> attempts = new ArrayList<>();
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER =
        new NoOpTestEventsHandler<FeatureRuntime, TestDescriptor>() {
          private boolean failed;

          @Override
          public TestExecutionPolicy executionPolicy(
              TestIdentifier test, TestSourceData source, Collection<String> tags) {
            return new EarlyFlakeDetection(
                List.of(new ExecutionsByDuration(Long.MAX_VALUE, 2)), false);
          }

          @Override
          public void onTestFailure(TestDescriptor test, Throwable error) {
            failed = true;
          }

          @Override
          public void onTestFinish(
              TestDescriptor test, Long endTime, TestExecutionTracker tracker) {
            TestStatus status = failed ? TestStatus.fail : TestStatus.pass;
            attempts.add(status);
            TestExecutionTracker.ExecutionOutcome outcome = tracker.registerExecution(status, 0);
            if (outcomes != null) {
              outcomes.add(outcome);
            }
            failed = false;
          }
        };
    return attempts;
  }

  @Test
  void standaloneScenarioKeepsItsFailTagFailureAfterEarlyFlakeDetection() {
    List<TestStatus> attempts = registerEfdHandler(null);
    Flaky.resetEfd();
    Resource resource =
        Resource.path("classpath:org/example/test_efd_fail_tag_pass_then_fail.feature");
    Feature feature = Feature.read(resource);
    Scenario scenario = feature.getSections().getFirst().getScenario();
    Suite suite =
        Runner.features(feature).outputDir(OUTPUT_DIRECTORY + "/fail-tag-suppression").buildSuite();
    ScenarioRuntime tracked = new ScenarioRuntime(FeatureRuntime.of(suite, feature), scenario);

    assertTrue(tracked.call().isPassed());
    assertEquals(List.of(TestStatus.pass, TestStatus.fail), attempts);

    ScenarioResult standalone = new ScenarioRuntime(new KarateJs(resource), scenario).call();

    assertTrue(standalone.isFailed(), "Karate must fail an @fail scenario when its steps pass");
    assertEquals(
        ScenarioResult.EXPECT_TEST_TO_FAIL_BECAUSE_OF_FAIL_TAG, standalone.getError().getMessage());
    assertEquals(List.of(TestStatus.pass, TestStatus.fail), attempts);
  }

  @Test
  void standaloneNonFailScenarioKeepsItsStepFailureAfterEarlyFlakeDetection() {
    List<TestStatus> attempts = registerEfdHandler(null);
    Flaky.resetEfd();
    Resource resource = Resource.path("classpath:org/example/test_efd_pass_then_fail.feature");
    Feature feature = Feature.read(resource);
    Scenario scenario = feature.getSections().getFirst().getScenario();
    Suite suite =
        Runner.features(feature).outputDir(OUTPUT_DIRECTORY + "/step-suppression").buildSuite();
    ScenarioRuntime tracked = new ScenarioRuntime(FeatureRuntime.of(suite, feature), scenario);

    assertTrue(tracked.call().isPassed());
    assertEquals(List.of(TestStatus.pass, TestStatus.fail), attempts);

    ScenarioResult standalone = new ScenarioRuntime(new KarateJs(resource), scenario).call();

    assertTrue(standalone.isFailed(), "Standalone scenario must keep its failing step");
    assertEquals(List.of(TestStatus.pass, TestStatus.fail), attempts);
  }

  @Test
  void reusedParsedFeatureGetsFreshExecutionPolicyPerSuite() {
    List<TestExecutionTracker.ExecutionOutcome> outcomes = new ArrayList<>();
    List<TestStatus> attempts = registerEfdHandler(outcomes);
    TestFailTagRetryDoesNotAbortSuiteKarate.resetAttempts();
    Feature feature =
        Feature.read(
            Resource.path(
                "classpath:org/example/test_efd_fail_tag_retry_does_not_abort_suite.feature"));

    SuiteResult firstSuite =
        Runner.features(feature)
            .outputDir(OUTPUT_DIRECTORY + "/reused-feature-suite-1")
            .parallel(1);
    assertEquals(0, firstSuite.getScenarioFailedCount(), () -> firstSuite.getErrors().toString());
    assertEquals(2, firstSuite.getScenarioPassedCount());

    int attemptsBeforeSecondSuite = attempts.size();
    int outcomesBeforeSecondSuite = outcomes.size();

    // Reuse the same parsed Feature in a second tracked suite where the @fail scenario's steps
    // unexpectedly pass on the first attempt. A fresh EFD policy must not inherit the first
    // suite's pass, so abortSuiteOnFailure aborts the second suite and records an unsuppressed
    // final failure.
    SuiteResult secondSuite =
        Runner.features(feature)
            .outputDir(OUTPUT_DIRECTORY + "/reused-feature-suite-2")
            .parallel(1);
    assertEquals(1, secondSuite.getScenarioFailedCount());
    assertEquals(0, secondSuite.getScenarioPassedCount());
    assertEquals(
        List.of(TestStatus.fail), attempts.subList(attemptsBeforeSecondSuite, attempts.size()));
    List<TestExecutionTracker.ExecutionOutcome> secondSuiteOutcomes =
        outcomes.subList(outcomesBeforeSecondSuite, outcomes.size());
    assertEquals(1, secondSuiteOutcomes.size());
    assertFalse(secondSuiteOutcomes.getFirst().failureSuppressed());
    assertTrue(secondSuiteOutcomes.getFirst().lastExecution());
    assertEquals(TestStatus.fail, secondSuiteOutcomes.getFirst().finalStatus());
  }
}
