package datadog.trace.instrumentation.java.concurrent.structuredconcurrency25;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.InstrumentationContext.get;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.capture;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.TaskScopeStateRegistry.FACTORY;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.TaskScopeStateRegistry.STRUCTURED_TASK_SCOPE_CLASS_NAME;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.TaskScopeStateRegistry.TASK_SCOPE_STATE_REGISTRY_CLASS_NAME;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.java.concurrent.State;
import datadog.trace.bootstrap.instrumentation.java.concurrent.TaskScopeStateRegistry;
import net.bytebuddy.asm.Advice.Argument;
import net.bytebuddy.asm.Advice.FieldValue;
import net.bytebuddy.asm.Advice.OnMethodExit;
import net.bytebuddy.asm.Advice.This;

/**
 * This instrumentation captures the active context at StructuredTaskScope subtask creation
 * (SubtaskImpl). The context is then activated and closed by the {@link Runnable} instrumentation
 * (SubtaskImpl implementing {@link Runnable}).
 *
 * <p>The subtask state is also tracked in its scope's {@link TaskScopeStateRegistry} until the
 * subtask runs, so {@link StructuredTaskScope25Instrumentation} can release its continuation at
 * scope close otherwise.
 */
@SuppressWarnings("unused")
public class StructuredTaskScope25TaskInstrumentation
    implements Instrumenter.ForBootstrap,
    Instrumenter.ForSingleType,
    Instrumenter.HasMethodAdvice
{
  @Override
  public String instrumentedType() {
    return "java.util.concurrent.StructuredTaskScopeImpl$SubtaskImpl";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(isConstructor(), getClass().getName() + "$ConstructorAdvice");
    transformer.applyAdvice(
        isMethod().and(named("run")).and(takesArguments(0)),
        getClass().getName() + "$RunAdvice"
    );
  }

  public static final class ConstructorAdvice {
    /**
     * Captures task scope to be restored at the start of SubtaskImpl.run() method by {@link
     * Runnable} instrumentation, and registers the subtask in its scope's {@link
     * TaskScopeStateRegistry} to release the continuation at scope close if the subtask never runs.
     *
     * @param subTaskImpl The StructuredTaskScopeImpl.SubtaskImpl object (the advice is compiled
     *     against Java 8 so the type from JDK25 can't be referred, using its {@link Runnable}
     *     interface instead).
     * @param scope The StructuredTaskScopeImpl object owning the subtask (the advice is compiled
     *     against Java 8 so the type from JDK25 can't be referred, using {@link Object} instead).
     */
    @OnMethodExit(suppress = Throwable.class)
    public static void captureScope(@This Runnable subTaskImpl, @Argument(0) Object scope) {
      ContextStore<Runnable, State> stateStore = get(Runnable.class, State.class);
      capture(stateStore, subTaskImpl);
      // Ensure state was captured before recording for cancellation on scope close
      State state = stateStore.get(subTaskImpl);
      if (state != null) {
        ContextStore<Object, TaskScopeStateRegistry> registryStore =
            get(STRUCTURED_TASK_SCOPE_CLASS_NAME, TASK_SCOPE_STATE_REGISTRY_CLASS_NAME);
        registryStore.getOrCreate(scope, FACTORY).add(state);
      }
    }
  }

  public static final class RunAdvice {
    /**
     * Unregisters the subtask state from its scope's {@link TaskScopeStateRegistry} once the
     * subtask ran, releasing its continuation if the {@link Runnable} instrumentation did not
     * consume it (e.g. when that integration is disabled).
     *
     * @param subTaskImpl The StructuredTaskScopeImpl.SubtaskImpl object (the advice is compiled
     *     against Java 8 so the type from JDK25 can't be referred, using its {@link Runnable}
     *     interface instead).
     * @param scope The StructuredTaskScopeImpl object owning the subtask (the advice is compiled
     *     against Java 8 so the type from JDK25 can't be referred, using {@link Object} instead).
     */
    @OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void unregisterState(
        @This Runnable subTaskImpl,
        @FieldValue("scope") Object scope
    ) {
      ContextStore<Runnable, State> stateStore = get(Runnable.class, State.class);
      State state = stateStore.get(subTaskImpl);
      if (state != null) {
        state.closeContinuation();
        ContextStore<Object, TaskScopeStateRegistry> registryStore =
            get(STRUCTURED_TASK_SCOPE_CLASS_NAME, TASK_SCOPE_STATE_REGISTRY_CLASS_NAME);
        TaskScopeStateRegistry registry = registryStore.get(scope);
        if (registry != null) {
          registry.remove(state);
        }
      }
    }
  }
}
