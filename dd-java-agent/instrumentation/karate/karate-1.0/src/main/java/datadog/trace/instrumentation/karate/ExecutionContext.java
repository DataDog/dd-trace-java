package datadog.trace.instrumentation.karate;

import com.intuit.karate.core.Scenario;
import com.intuit.karate.core.StepResult;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.config.TestSourceData;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import java.util.Collection;
import java.util.concurrent.TimeUnit;

public class ExecutionContext {

  private final TestExecutionPolicy executionPolicy;
  private boolean suppressFailures;
  private long startNanos;
  private StepResult lastSuppressedStepResult;

  public ExecutionContext(TestExecutionPolicy executionPolicy) {
    this.executionPolicy = executionPolicy;
  }

  public void beforeExecution() {
    this.startNanos = System.nanoTime();
    this.suppressFailures = executionPolicy.suppressFailures();
  }

  public void clearSuppressFailures() {
    this.suppressFailures = false;
  }

  public boolean shouldSuppressFailures() {
    if (!suppressFailures) {
      return false;
    }
    long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    return executionPolicy.suppressCurrentFailure(durationMillis);
  }

  public void setLastSuppressedStepResult(StepResult stepResult) {
    this.lastSuppressedStepResult = stepResult;
  }

  public StepResult getAndClearLastSuppressedStepResult() {
    StepResult stepResult = this.lastSuppressedStepResult;
    this.lastSuppressedStepResult = null;
    return stepResult;
  }

  public TestExecutionPolicy getExecutionPolicy() {
    return executionPolicy;
  }

  public static ExecutionContext create(Scenario scenario) {
    TestIdentifier testIdentifier = KarateUtils.toTestIdentifier(scenario);
    Collection<String> testTags = scenario.getTagsEffective().getTagKeys();
    return new ExecutionContext(
        TestEventsHandlerHolder.TEST_EVENTS_HANDLER.executionPolicy(
            testIdentifier, TestSourceData.UNKNOWN, testTags));
  }
}
