package datadog.trace.instrumentation.karate;

import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_ENABLED;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.example.KarateReports.OUTPUT_DIRECTORY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.condition.JRE.JAVA_23;

import com.intuit.karate.Results;
import com.intuit.karate.Runner;
import com.intuit.karate.core.Feature;
import com.intuit.karate.core.FeatureRuntime;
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
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.example.Flaky;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;

@EnabledForJreRange(max = JAVA_23)
@DisableTestTrace(reason = "only track the Karate scenario")
@WithConfig(key = CIVISIBILITY_ENABLED, value = "true")
class ReusedScenarioSuppressionForkedTest extends AbstractInstrumentationTest {

  private static final class RecordingEfdEventsHandler
      extends NoOpTestEventsHandler<FeatureRuntime, TestDescriptor> {
    final List<TestStatus> attempts = new ArrayList<>();
    final List<TestExecutionTracker.ExecutionOutcome> outcomes = new ArrayList<>();
    private boolean failed;

    @Override
    public TestExecutionPolicy executionPolicy(
        TestIdentifier test, TestSourceData source, Collection<String> tags) {
      return new EarlyFlakeDetection(
          singletonList(new ExecutionsByDuration(Long.MAX_VALUE, 2)), false);
    }

    @Override
    public void onTestFailure(TestDescriptor test, Throwable error) {
      failed = true;
    }

    @Override
    public void onTestFinish(TestDescriptor test, Long endTime, TestExecutionTracker tracker) {
      TestStatus status = failed ? TestStatus.fail : TestStatus.pass;
      attempts.add(status);
      outcomes.add(tracker.registerExecution(status, 0));
      failed = false;
    }
  }

  @Test
  void reusedParsedFeatureGetsFreshExecutionPolicyPerRun() {
    InstrumentationBridge.registerTestEventsHandlerFactory(new NoOpTestEventsHandler.Factory());
    RecordingEfdEventsHandler handler = new RecordingEfdEventsHandler();
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER = handler;
    try {
      Flaky.resetEfd();
      Feature feature = Feature.read("classpath:org/example/test_efd_pass_then_fail.feature");

      Results firstRun =
          Runner.builder()
              .features(feature)
              .reportDir(OUTPUT_DIRECTORY + "/reused-feature-run-1")
              .parallel(1);
      assertEquals(0, firstRun.getFailCount(), firstRun::getErrorMessages);
      assertEquals(asList(TestStatus.pass, TestStatus.fail), handler.attempts);
      assertEquals(2, handler.outcomes.size());
      assertTrue(handler.outcomes.get(1).failureSuppressed());
      assertTrue(handler.outcomes.get(1).lastExecution());
      assertEquals(TestStatus.pass, handler.outcomes.get(1).finalStatus());

      int attemptsBeforeSecondRun = handler.attempts.size();
      int outcomesBeforeSecondRun = handler.outcomes.size();

      // Reuse the same parsed Feature in a second run where every attempt fails. A fresh EFD policy
      // must not inherit the first run's pass, so the second run executes its full retry budget and
      // fails the build with an unsuppressed final failure.
      Results secondRun =
          Runner.builder()
              .features(feature)
              .reportDir(OUTPUT_DIRECTORY + "/reused-feature-run-2")
              .parallel(1);
      assertTrue(
          secondRun.getFailCount() > 0,
          "Reused scenario must fail the second run when every attempt fails");
      assertEquals(
          asList(TestStatus.fail, TestStatus.fail),
          handler.attempts.subList(attemptsBeforeSecondRun, handler.attempts.size()));
      List<TestExecutionTracker.ExecutionOutcome> secondRunOutcomes =
          handler.outcomes.subList(outcomesBeforeSecondRun, handler.outcomes.size());
      assertEquals(2, secondRunOutcomes.size());
      assertTrue(secondRunOutcomes.get(0).failureSuppressed());
      assertFalse(secondRunOutcomes.get(0).lastExecution());
      assertFalse(secondRunOutcomes.get(1).failureSuppressed());
      assertTrue(secondRunOutcomes.get(1).lastExecution());
      assertEquals(TestStatus.fail, secondRunOutcomes.get(1).finalStatus());
    } finally {
      TestEventsHandlerHolder.stop();
    }
  }
}
