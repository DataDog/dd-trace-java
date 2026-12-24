package datadog.trace.instrumentation.java.lang;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isStatic;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.instrumentation.shutdown.ShutdownHelper;
import java.util.Set;
import net.bytebuddy.asm.Advice;

/**
 * Runs agent cleanup around JVM shutdown hooks. CI Visibility keeps telemetry running until the
 * hooks finish so its final session metrics reach telemetry.
 */
@AutoService(InstrumenterModule.class)
public class ShutdownInstrumentation extends InstrumenterModule
    implements Instrumenter.ForBootstrap, Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public ShutdownInstrumentation() {
    super("shutdown");
  }

  @Override
  public boolean isApplicable(Set<TargetSystem> enabledSystems) {
    return enabledSystems.contains(TargetSystem.TRACING)
        || enabledSystems.contains(TargetSystem.CIVISIBILITY);
  }

  @Override
  public String instrumentedType() {
    return "java.lang.Shutdown";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    String adviceClass =
        getClass().getName()
            + (InstrumenterConfig.get().isCiVisibilityEnabled()
                ? "$CiVisibilityShutdownAdvice"
                : "$ShutdownAdvice");
    transformer.applyAdvice(isMethod().and(isStatic()).and(named("runHooks")), adviceClass);
  }

  public static class CiVisibilityShutdownAdvice {

    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void methodEnter() {
      ShutdownHelper.shutdownAgentWithoutTelemetry();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void methodExit() {
      ShutdownHelper.shutdownTelemetry();
    }

    public static void muzzleCheck() {}
  }

  public static class ShutdownAdvice {

    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void methodEnter() {
      // let's intercept the `runHooks` method before any of the hooks run
      ShutdownHelper.shutdownAgent();
    }

    public static void muzzleCheck() {}
  }
}
