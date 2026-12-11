package datadog.trace.instrumentation.karate;

import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import com.google.auto.service.AutoService;
import com.intuit.karate.Runner;
import com.intuit.karate.RuntimeHook;
import com.intuit.karate.core.FeatureRuntime;
import com.intuit.karate.core.ScenarioRuntime;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.InstrumentationContext;
import java.util.HashMap;
import java.util.Map;
import net.bytebuddy.asm.Advice;

@AutoService(InstrumenterModule.class)
public class KarateInstrumentation extends InstrumenterModule.CiVisibility
    implements Instrumenter.ForSingleType,
    Instrumenter.HasMethodAdvice
{
  public KarateInstrumentation() {
    super("ci-visibility", "karate");
  }

  @Override
  public String instrumentedType() {
    return "com.intuit.karate.Runner$Builder";
  }

  @Override
  public Map<String, String> contextStore() {
    Map<String, String> stores = new HashMap<>();
    stores.put("com.intuit.karate.core.FeatureRuntime", packageName + ".FeatureSuite");
    stores.put(
        "com.intuit.karate.core.ScenarioRuntime",
        packageName + ".KarateTracingHook$StepContext"
    );
    return stores;
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isConstructor(),
        KarateInstrumentation.class.getName() + "$KarateAdvice"
    );
  }

  public static class KarateAdvice {
    @Advice.OnMethodExit
    public static void onRunnerBuilderConstructorExit(@Advice.This Runner.Builder<?> runnerBuilder) {
      ContextStore<FeatureRuntime, FeatureSuite> featureSuites =
          InstrumentationContext.get(FeatureRuntime.class, FeatureSuite.class);
      ContextStore<ScenarioRuntime, KarateTracingHook.StepContext> stepContexts =
          InstrumentationContext.get(ScenarioRuntime.class, KarateTracingHook.StepContext.class);
      runnerBuilder.hook(new KarateTracingHook(featureSuites, stepContexts));
    }

    // Karate 1.0.0 and above
    public static void muzzleCheck(RuntimeHook runtimeHook) {
      runtimeHook.beforeSuite(null);
    }
  }
}
