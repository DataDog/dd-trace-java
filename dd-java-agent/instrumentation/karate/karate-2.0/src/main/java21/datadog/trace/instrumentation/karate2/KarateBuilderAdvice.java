package datadog.trace.instrumentation.karate2;

import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.InstrumentationContext;
import io.karatelabs.core.FeatureRuntime;
import io.karatelabs.core.RunEvent;
import io.karatelabs.core.RunListener;
import io.karatelabs.core.Runner;
import io.karatelabs.core.ScenarioResult;
import io.karatelabs.core.ScenarioRuntime;
import net.bytebuddy.asm.Advice;

/** Advice for the {@code io.karatelabs.core.Runner.Builder} constructor. */
public class KarateBuilderAdvice {

  @Advice.OnMethodExit
  public static void onRunnerBuilderConstructorExit(@Advice.This Runner.Builder builder) {
    ContextStore<ScenarioResult, ExecutionContext> scenarioContext =
        InstrumentationContext.get(ScenarioResult.class, ExecutionContext.class);
    ContextStore<FeatureRuntime, FeatureSuite> featureSuites =
        InstrumentationContext.get(FeatureRuntime.class, FeatureSuite.class);
    ContextStore<ScenarioRuntime, KarateTracingListener.StepContext> stepContexts =
        InstrumentationContext.get(ScenarioRuntime.class, KarateTracingListener.StepContext.class);
    builder.listener(new KarateTracingListener(scenarioContext, featureSuites, stepContexts));
  }

  // Karate 2.0.0 and above
  public static void muzzleCheck(RunListener runListener) {
    runListener.onEvent((RunEvent) null);
  }
}
