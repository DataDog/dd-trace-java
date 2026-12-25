package datadog.trace.instrumentation.karate2;

import datadog.trace.api.civisibility.execution.FinalizingExecutionTracker;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.api.civisibility.execution.TestExecutionTracker;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.InstrumentationContext;
import io.karatelabs.core.FeatureRuntime;
import io.karatelabs.core.RunEvent;
import io.karatelabs.core.RunListener;
import io.karatelabs.core.ScenarioResult;
import io.karatelabs.core.ScenarioRuntime;
import io.karatelabs.core.StepResult;
import io.karatelabs.gherkin.Scenario;
import java.util.List;
import net.bytebuddy.asm.Advice;

/** Advice classes for {@code io.karatelabs.core.ScenarioRuntime}/{@code ScenarioResult}. */
public class KarateScenarioAdvice {

  public static class RetryAdvice {
    @Advice.OnMethodEnter
    public static ExecutionContext beforeExecute(@Advice.This ScenarioRuntime scenarioRuntime) {
      if (KarateTracingListener.skipTracking(scenarioRuntime)) {
        return null;
      }

      // Scope each ExecutionContext to the active attempt's ScenarioResult (shared only with this
      // run's retries below) so reused parsed Features/Scenarios across suites or standalone runs
      // never inherit stale policy or suppression state.
      ScenarioResult scenarioResult = scenarioRuntime.getResult();
      ContextStore<ScenarioResult, ExecutionContext> resultContext =
          InstrumentationContext.get(ScenarioResult.class, ExecutionContext.class);
      ExecutionContext executionContext = resultContext.get(scenarioResult);
      if (executionContext == null) {
        if (KarateUtils.isSuiteAborted(scenarioRuntime)) {
          return null;
        }
        executionContext = ExecutionContext.create(scenarioRuntime.getScenario());
        resultContext.put(scenarioResult, executionContext);
      }
      executionContext.setTestStarted(false);

      // Indicate beforehand whether failures should be suppressed. This aligns the ordering with
      // the rest of the frameworks.
      executionContext.beforeExecution();
      return executionContext;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void afterExecute(
        @Advice.This ScenarioRuntime scenarioRuntime,
        @Advice.Enter ExecutionContext context,
        @Advice.Thrown Throwable thrown,
        @Advice.Return(readOnly = false) ScenarioResult result) {
      if (context == null) {
        return;
      }

      ContextStore<ScenarioResult, ExecutionContext> resultContext =
          InstrumentationContext.get(ScenarioResult.class, ExecutionContext.class);
      resultContext.remove(scenarioRuntime.getResult());

      if (thrown != null || !context.isTestStarted()) {
        // avoid retrying an aborted scenario that did not start, as the execution policy will not
        // advance and loop
        return;
      }

      Scenario scenario = scenarioRuntime.getScenario();
      boolean suiteAborted = KarateUtils.isSuiteAborted(scenarioRuntime);
      TestExecutionPolicy executionPolicy = context.getExecutionPolicy();
      boolean suppressInvertedFailure =
          scenario.isFail()
              && result != null
              && result.isFailed()
              && (!suiteAborted || executionPolicy.suppressFailuresOnLastExecution())
              && context.shouldSuppressFailures();
      Throwable invertedError = suppressInvertedFailure ? result.getError() : null;
      TestExecutionTracker executionTracker = executionPolicy;
      if (suiteAborted && executionPolicy.suppressFailures()) {
        boolean failureSuppressedOnAbort =
            executionPolicy.suppressFailuresOnLastExecution()
                && (suppressInvertedFailure || result == null || !result.isFailed());
        executionTracker =
            FinalizingExecutionTracker.wrap(executionPolicy, failureSuppressedOnAbort);
      }
      KarateTracingListener.afterScenario(
          scenarioRuntime,
          result,
          context,
          executionTracker,
          InstrumentationContext.get(FeatureRuntime.class, FeatureSuite.class));
      if (suppressInvertedFailure) {
        context.setLastSuppressedError(invertedError);
        suppressScenarioFailure(result);
      }

      if (CallDepthThreadLocalMap.incrementCallDepth(ScenarioRuntime.class) > 0) {
        // retry invoked below
        return;
      }

      try {
        ScenarioResult finalResult = result;
        boolean retryAborted = false;
        while (executionPolicy.applicable()) {
          if (KarateUtils.isSuiteAborted(scenarioRuntime)) {
            retryAborted = true;
            break;
          }
          ScenarioRuntime retry =
              new ScenarioRuntime(scenarioRuntime.getFeatureRuntime(), scenario);
          resultContext.put(retry.getResult(), context);
          ScenarioResult retryResult;
          try {
            retryResult = retry.call();
          } finally {
            resultContext.remove(retry.getResult());
          }
          if (!context.isTestStarted()) {
            retryAborted = true;
            break;
          }
          finalResult = retryResult;
        }

        if (finalResult != null
            && !finalResult.isFailed()
            && (executionPolicy.shouldPropagateFailure()
                || (retryAborted && executionPolicy.hasSuppressedFailure()))) {
          Throwable suppressed = context.getAndClearLastSuppressedError();
          finalResult.addStepResult(
              StepResult.fakeFailure(
                  "Previous test execution failed",
                  System.currentTimeMillis(),
                  suppressed != null
                      ? suppressed
                      : new AssertionError(
                          "Previous test execution failed before retry was skipped")));
        }

        // override the return value so the final attempt is the one recorded.
        result = finalResult;
      } finally {
        CallDepthThreadLocalMap.reset(ScenarioRuntime.class);
      }
    }

    // Karate 2.0.0 and above
    public static void muzzleCheck(RunListener runListener) {
      runListener.onEvent((RunEvent) null);
    }
  }

  public static class SuppressErrorAdvice {
    @Advice.OnMethodEnter
    public static void onAddingStepResult(
        @Advice.This ScenarioResult result,
        @Advice.Argument(value = 0, readOnly = false) StepResult stepResult,
        @Advice.FieldValue("scenario") Scenario scenario) {

      // Keep expected failures intact so Karate can apply the @fail result inversion.
      if (stepResult.isFailed() && !scenario.isFail()) {
        ExecutionContext executionContext =
            InstrumentationContext.get(ScenarioResult.class, ExecutionContext.class).get(result);
        if (executionContext == null) {
          return;
        }

        // Suppress every failing step of a to-be-retried attempt (not just the first): with
        // continueOnStepFailure a single attempt can add multiple failing steps, and any leak
        // would mark the retry attempt's result failed.
        if (executionContext.shouldSuppressFailures()) {
          // v2 StepResult is immutable: preserve the error out-of-band, then replace the failing
          // step with a skipped one so the scenario no longer counts as failed.
          executionContext.setSuppressedError(stepResult.getError());
          stepResult = StepResult.skipped(stepResult.getStep(), stepResult.getStartTime());
        }
      }
    }

    // Karate 2.0.0 and above
    public static void muzzleCheck(RunListener runListener) {
      runListener.onEvent((RunEvent) null);
    }
  }

  public static class SuppressFailTagErrorAdvice {
    @Advice.OnMethodExit
    public static void afterFailTagApplied(@Advice.This ScenarioResult result) {
      if (!result.isFailed()) {
        return;
      }

      ExecutionContext context =
          InstrumentationContext.get(ScenarioResult.class, ExecutionContext.class).get(result);
      // Karate checks abortSuiteOnFailure immediately after applying @fail. Suppress here only
      // when the policy can accept the result even if no further execution takes place.
      if (context != null
          && context.isTestStarted()
          && context.getExecutionPolicy().suppressFailuresOnLastExecution()) {
        context.setSuppressedError(result.getError());
        suppressScenarioFailure(result);
      }
    }
  }

  public static void suppressScenarioFailure(ScenarioResult result) {
    List<StepResult> stepResults = result.getStepResults();
    for (int i = 0; i < stepResults.size(); i++) {
      StepResult stepResult = stepResults.get(i);
      if (stepResult.isFailed()) {
        if (result.isFailTagApplied() && i == stepResults.size() - 1) {
          String log =
              stepResult.getLog() != null
                  ? stepResult.getLog()
                  : ScenarioResult.EXPECT_TEST_TO_FAIL_BECAUSE_OF_FAIL_TAG;
          stepResults.set(i, StepResult.fakeSuccess(log, stepResult.getStartTime()));
        } else {
          stepResults.set(i, StepResult.skipped(stepResult.getStep(), stepResult.getStartTime()));
        }
      }
    }
  }

  private KarateScenarioAdvice() {}
}
