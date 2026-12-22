package datadog.trace.instrumentation.akka.concurrent;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.endTaskScope;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.startTaskScope;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isSynthetic;
import static net.bytebuddy.matcher.ElementMatchers.nameEndsWith;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.java.concurrent.State;
import java.util.Collections;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

/** Active span capturing and continuation for Akka's async scheduled tasks. */
@AutoService(InstrumenterModule.class)
public class AkkaSchedulerInstrumentation extends InstrumenterModule.ContextTracking
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public AkkaSchedulerInstrumentation() {
    super("java_concurrent", "akka_concurrent", "akka_scheduler");
  }

  @Override
  protected boolean defaultEnabled() {
    return InstrumenterConfig.get().isAkkaSchedulerEnabled();
  }

  @Override
  public Map<String, String> contextStore() {
    return Collections.singletonMap(
        "akka.actor.LightArrayRevolverScheduler$TaskHolder", State.class.getName());
  }

  @Override
  public String instrumentedType() {
    return "akka.actor.LightArrayRevolverScheduler";
  }

  @Override
  public ElementMatcher<? super MethodDescription> methodIgnoreMatcher() {
    return isSynthetic().and(not(nameEndsWith("close$1")));
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
            .and(nameEndsWith("schedule"))
            .and(takesArgument(0, named("scala.concurrent.ExecutionContext")))
            .and(takesArgument(1, Runnable.class))
            .and(takesArgument(2, named("scala.concurrent.duration.FiniteDuration"))),
        getClass().getName() + "$Schedule");
    // Akka 2.6 runs TaskRunOnClose directly instead of calling TaskHolder.run().
    transformer.applyAdvice(
        isMethod()
            .and(nameEndsWith("close$1"))
            .and(takesArgument(1, named("akka.actor.LightArrayRevolverScheduler$TimerTask")))
            .and(takesArguments(2)),
        getClass().getName() + "$RunOnClose");
  }

  public static final class Schedule {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static AkkaSchedulerContext.Submission enter() {
      return AkkaSchedulerContext.enter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(
        @Advice.Enter AkkaSchedulerContext.Submission submission,
        @Advice.Thrown Throwable throwable) {
      AkkaSchedulerContext.exit(submission, throwable);
    }
  }

  public static final class RunOnClose {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope enter(@Advice.Argument(1) Object task) {
      return startTaskScope(
          InstrumentationContext.<Object, State>get(
              "akka.actor.LightArrayRevolverScheduler$TaskHolder",
              "datadog.trace.bootstrap.instrumentation.java.concurrent.State"),
          task);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter ContextScope scope) {
      endTaskScope(scope);
    }
  }
}
