package datadog.trace.instrumentation.karate;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;

import com.google.auto.service.AutoService;
import com.intuit.karate.RuntimeHook;
import com.intuit.karate.core.Result;
import com.intuit.karate.core.ScenarioResult;
import com.intuit.karate.core.ScenarioRuntime;
import com.intuit.karate.core.StepResult;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.Config;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.InstrumentationContext;
import java.util.Collections;
import java.util.Map;
import net.bytebuddy.asm.Advice;

@AutoService(InstrumenterModule.class)
public class KarateExecutionInstrumentation extends InstrumenterModule.CiVisibility
    implements Instrumenter.ForKnownTypes, Instrumenter.HasMethodAdvice {

  public KarateExecutionInstrumentation() {
    super("ci-visibility", "karate", "test-retry");
  }

  @Override
  public boolean isEnabled() {
    return super.isEnabled() && Config.get().isCiVisibilityExecutionPoliciesEnabled();
  }

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
      "com.intuit.karate.core.ScenarioRuntime", "com.intuit.karate.core.ScenarioResult"
    };
  }

  @Override
  public Map<String, String> contextStore() {
    return Collections.singletonMap(
        "com.intuit.karate.core.ScenarioResult", packageName + ".ExecutionContext");
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    // ScenarioRuntime
    transformer.applyAdvice(
        named("run").and(takesNoArguments()),
        KarateExecutionInstrumentation.class.getName() + "$RetryAdvice");

    // ScenarioResult
    transformer.applyAdvice(
        named("addStepResult")
            .and(takesArguments(1))
            .and(takesArgument(0, named("com.intuit.karate.core.StepResult"))),
        KarateExecutionInstrumentation.class.getName() + "$SuppressErrorAdvice");
  }

  public static class RetryAdvice {
    @Advice.OnMethodEnter
    public static ExecutionContext beforeExecute(@Advice.This ScenarioRuntime scenarioRuntime) {
      if (KarateTracingHook.skipTracking(scenarioRuntime)) {
        return null;
      }

      // Scope each ExecutionContext to the active attempt's ScenarioResult (shared only with this
      // run's retries below) so reused parsed Features/Scenarios across runs never inherit stale
      // policy or suppression state.
      ScenarioResult scenarioResult = scenarioRuntime.result;
      if (scenarioResult == null) {
        return null;
      }
      ContextStore<ScenarioResult, ExecutionContext> resultContext =
          InstrumentationContext.get(ScenarioResult.class, ExecutionContext.class);
      ExecutionContext executionContext = resultContext.get(scenarioResult);
      if (executionContext == null) {
        executionContext = ExecutionContext.create(scenarioRuntime.scenario);
        resultContext.put(scenarioResult, executionContext);
      }

      // Indicate beforehand if the failures should be suppressed. This aligns the ordering with the
      // rest of the frameworks
      TestExecutionPolicy executionPolicy = executionContext.getExecutionPolicy();
      executionContext.beforeExecution();

      scenarioRuntime.magicVariables.putIfAbsent(
          KarateUtils.EXECUTION_TRACKER_MAGICVARIABLE, executionPolicy);
      return executionContext;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void afterExecute(
        @Advice.This ScenarioRuntime scenarioRuntime,
        @Advice.Enter ExecutionContext context,
        @Advice.Thrown Throwable thrown) {
      if (context == null) {
        return;
      }

      ScenarioResult originalResult = scenarioRuntime.result;
      ContextStore<ScenarioResult, ExecutionContext> resultContext =
          InstrumentationContext.get(ScenarioResult.class, ExecutionContext.class);
      resultContext.remove(originalResult);

      if (thrown != null) {
        return;
      }

      if (CallDepthThreadLocalMap.incrementCallDepth(ScenarioRuntime.class) > 0) {
        // nested call
        return;
      }

      try {
        ScenarioResult finalResult = originalResult;
        TestExecutionPolicy executionPolicy = context.getExecutionPolicy();
        while (executionPolicy.applicable()) {
          ScenarioRuntime retry =
              new ScenarioRuntime(scenarioRuntime.featureRuntime, scenarioRuntime.scenario);
          resultContext.put(retry.result, context);
          retry.magicVariables.put(KarateUtils.EXECUTION_TRACKER_MAGICVARIABLE, executionPolicy);
          try {
            retry.run();
          } finally {
            resultContext.remove(retry.result);
          }
          retry.featureRuntime.result.addResult(retry.result);
          finalResult = retry.result;
        }

        // When the scenario is retried, the original runtime's result must reflect the final
        // attempt's outcome. To avoid final field modifications, the final attempt's failure is
        // reflected onto the original result via addStepResult
        if (finalResult.isFailed() && !originalResult.isFailed()) {
          originalResult.addStepResult(finalResult.getFailedStep());
        } else if (!finalResult.isFailed()
            && !originalResult.isFailed()
            && executionPolicy.shouldPropagateFailure()) {
          StepResult suppressedStep = context.getAndClearLastSuppressedStepResult();
          if (suppressedStep != null) {
            originalResult.addStepResult(suppressedStep);
          }
        }
      } finally {
        CallDepthThreadLocalMap.reset(ScenarioRuntime.class);
      }
    }

    // Karate 1.0.0 and above
    public static void muzzleCheck(RuntimeHook runtimeHook) {
      runtimeHook.beforeSuite(null);
    }
  }

  public static class SuppressErrorAdvice {
    @Advice.OnMethodEnter
    public static void onAddingStepResult(
        @Advice.This ScenarioResult scenarioResult,
        @Advice.Argument(value = 0, readOnly = false) StepResult stepResult) {

      Result result = stepResult.getResult();
      if (result.isFailed()) {
        ExecutionContext executionContext =
            InstrumentationContext.get(ScenarioResult.class, ExecutionContext.class)
                .get(scenarioResult);
        if (executionContext == null) {
          return;
        }

        // Suppress every failing step of a to-be-retried attempt (not just the first): with
        // continueOnStepFailure a single attempt can add multiple failing steps, and any leak would
        // mark the original runtime's result failed
        if (executionContext.shouldSuppressFailures()) {
          executionContext.setLastSuppressedStepResult(stepResult);
          stepResult = new StepResult(stepResult.getStep(), KarateUtils.abortedResult());
          stepResult.setFailedReason(result.getError());
          stepResult.setErrorIgnored(true);
        }
      }
    }

    // Karate 1.0.0 and above
    public static void muzzleCheck(RuntimeHook runtimeHook) {
      runtimeHook.beforeSuite(null);
    }
  }
}
