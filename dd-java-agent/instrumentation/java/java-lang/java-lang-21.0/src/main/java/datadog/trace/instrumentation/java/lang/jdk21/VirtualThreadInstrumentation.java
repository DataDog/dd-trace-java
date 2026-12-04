package datadog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.rootContext;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.AdviceUtils.logicalTaskOf;
import static datadog.trace.bootstrap.instrumentation.java.concurrent.ExcludeFilter.ExcludeType.RUNNABLE;
import static datadog.trace.bootstrap.instrumentation.java.lang.VirtualThreadHelper.VIRTUAL_THREAD_CLASS_NAME;
import static datadog.trace.bootstrap.instrumentation.java.lang.VirtualThreadHelper.VIRTUAL_THREAD_STATE_CLASS_NAME;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.environment.JavaVirtualMachine;
import datadog.trace.agent.tooling.ExcludeFilterProvider;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.ExcludeFilter;
import datadog.trace.bootstrap.instrumentation.java.concurrent.State;
import datadog.trace.bootstrap.instrumentation.java.lang.VirtualThreadState;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RunnableFuture;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.asm.Advice.OnMethodEnter;
import net.bytebuddy.asm.Advice.OnMethodExit;

/**
 * Instruments {@code VirtualThread} to propagate the context across mount/unmount cycles using
 * {@link Context#swap()}, and {@link ContextContinuation} to prevent context scope to complete
 * before the thread finishes.
 *
 * <p>The lifecycle is as follows:
 *
 * <ol>
 *   <li>{@code init()}: captures the current {@link Context} and an {@link ContextContinuation} to
 *       prevent the enclosing context scope from completing early.
 *   <li>On JDK 22 and later, {@code run(Runnable)} seeds the virtual thread's saved context once
 *       and retains its state in the continuation frame across park/unpark cycles.
 *   <li>On JDK 21, or when context listeners require per-mount notification, {@code mount()} and
 *       {@code unmount()} retain state-backed context swaps. Otherwise, and for a thread created
 *       without a context, they only update carrier-local profiler context when required. Every
 *       {@code unmount()} clears the carrier-local profiler context.
 *   <li>{@code afterDone()} / {@code afterTerminate()} releases the retained continuation so the
 *       enclosing context scope can complete.
 * </ol>
 *
 * <p>On JDK 22 and later, {@code run(Runnable)} is the one-shot continuation body and executes
 * after the first mount, when the current thread is the virtual thread. Its advice local is
 * preserved with the continuation across yields. {@code runContinuation()} cannot serve this
 * purpose because it executes once per mount and starts while the carrier is still the current
 * thread. JDK 21 retains the per-mount path because this internal ordering differs across its
 * update releases.
 *
 * @see VirtualThreadState
 */
@SuppressWarnings("unused")
@AutoService(InstrumenterModule.class)
public final class VirtualThreadInstrumentation extends InstrumenterModule.ContextTracking
    implements Instrumenter.ForBootstrap,
        Instrumenter.ForSingleType,
        Instrumenter.HasMethodAdvice,
        ExcludeFilterProvider {

  /**
   * Preloads mount/unmount helpers to avoid class loading during a JVMTI mount transition. Class
   * loading can wait for that same transition to finish, or pin carriers in synchronized jar I/O.
   */
  private static final String[] PRELOAD_CLASS_NAMES = {
    VIRTUAL_THREAD_STATE_CLASS_NAME,
    "datadog.trace.core.scopemanager.ScopeContext",
    "datadog.trace.core.scopemanager.ScopeStack",
    "datadog.trace.bootstrap.instrumentation.api.LogicalTasks",
    "datadog.trace.bootstrap.instrumentation.api.LogicalTask",
    "datadog.trace.bootstrap.instrumentation.api.LogicalTraceState"
  };

  public VirtualThreadInstrumentation() {
    super("java-lang", "java-lang-21", "virtual-thread");
  }

  @Override
  public String[] preloadClassNames() {
    return PRELOAD_CLASS_NAMES;
  }

  @Override
  public String instrumentedType() {
    return VIRTUAL_THREAD_CLASS_NAME;
  }

  @Override
  public boolean isEnabled() {
    return JavaVirtualMachine.isJavaVersionAtLeast(21) && super.isEnabled();
  }

  @Override
  public Map<ExcludeFilter.ExcludeType, ? extends Collection<String>> excludedClasses() {
    // VirtualThread context is managed directly across its internal lifecycle.
    return singletonMap(RUNNABLE, singletonList(VIRTUAL_THREAD_CLASS_NAME));
  }

  @Override
  public Map<String, String> contextStore() {
    Map<String, String> stores = new HashMap<>();
    stores.put(VIRTUAL_THREAD_CLASS_NAME, VIRTUAL_THREAD_STATE_CLASS_NAME);
    // read only, for the CPA task of the task the thread runs
    stores.put("java.lang.Runnable", State.class.getName());
    stores.put("java.util.concurrent.RunnableFuture", State.class.getName());
    return stores;
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isConstructor()
            .and(takesArguments(Executor.class, String.class, int.class, Runnable.class)),
        getClass().getName() + "$Construct");
    // JDK 22+ enters run(Runnable) after the first mount with the virtual thread current. JDK 21
    // update releases differ, so they retain context swaps on every mount and unmount.
    if (JavaVirtualMachine.isJavaVersionAtLeast(22)) {
      transformer.applyAdvice(
          isMethod().and(named("run")).and(takesArguments(Runnable.class)).and(returns(void.class)),
          getClass().getName() + "$Run");
    }
    transformer.applyAdvice(
        isMethod()
            .and(
                namedOneOf(
                    "submitRunContinuation",
                    "lazySubmitRunContinuation",
                    "externalSubmitRunContinuation",
                    // JDK 25+ timed park; JDK 21 scheduleUnpark switches to the carrier thread, so
                    // its unpark task is only inlined by type (VirtualThread$$Lambda)
                    "schedule")),
        getClass().getName() + "$SchedulerSubmit");
    transformer.applyAdvice(isMethod().and(named("mount")), getClass().getName() + "$Mount");
    transformer.applyAdvice(isMethod().and(named("unmount")), getClass().getName() + "$Unmount");
    transformer.applyAdvice(
        isMethod().and(named("afterDone")).and(takesArguments(boolean.class)),
        getClass().getName() + "$AfterDone");
    transformer.applyAdvice(
        isMethod().and(named("afterTerminate")).and(takesArguments(boolean.class, boolean.class)),
        getClass().getName() + "$AfterDone");
  }

  public static final class Construct {
    @OnMethodExit(suppress = Throwable.class)
    public static void afterInit(
        @Advice.This Object virtualThread, @Advice.Argument(3) Runnable task) {
      Context context = currentContext();
      if (context == rootContext()) {
        return; // No active context to propagate, avoid creating state
      }
      if (!VirtualThreadState.shouldPropagateContext(task)) {
        return;
      }
      ContextContinuation continuation = context.capture();
      if (LogicalTasks.CONFIGURED) {
        // the virtual thread runs the CPA task of the executor task it runs (a TaskRunner or a
        // ThreadBoundFuture), or its own one forked from the creating thread's task
        LogicalTask inner =
            task instanceof RunnableFuture
                ? logicalTaskOf(
                    InstrumentationContext.get(RunnableFuture.class, State.class)
                        .get((RunnableFuture<?>) task))
                : logicalTaskOf(InstrumentationContext.get(Runnable.class, State.class).get(task));
        context = LogicalTasks.taskContext(continuation, task, inner, context);
      }
      VirtualThreadState state = new VirtualThreadState(context, continuation);
      ContextStore<Object, Object> store =
          InstrumentationContext.get(VIRTUAL_THREAD_CLASS_NAME, VIRTUAL_THREAD_STATE_CLASS_NAME);
      store.put(virtualThread, state);
    }
  }

  public static final class Run {
    @OnMethodEnter(suppress = Throwable.class)
    public static void onRun(
        @Advice.This Object virtualThread,
        @Advice.Local("virtualThreadState") VirtualThreadState state) {
      if (!VirtualThreadState.usePerMountContext()) {
        ContextStore<Object, VirtualThreadState> store =
            InstrumentationContext.get(VIRTUAL_THREAD_CLASS_NAME, VIRTUAL_THREAD_STATE_CLASS_NAME);
        state = store.get(virtualThread);
        if (state != null) {
          state.onRun();
        }
      }
    }

    @OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void afterRun(@Advice.Local("virtualThreadState") VirtualThreadState state) {
      if (state != null) {
        state.afterRun();
      }
    }
  }

  /**
   * The scheduler's continuation and timeout tasks run the thread's own work or unpark it: no CPA
   * task of their own.
   */
  public static final class SchedulerSubmit {
    @OnMethodEnter(suppress = Throwable.class)
    public static boolean enter() {
      return LogicalTasks.CONFIGURED && LogicalTasks.enterSchedulerSubmit();
    }

    @OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter boolean entered) {
      if (entered) {
        LogicalTasks.exitSchedulerSubmit();
      }
    }
  }

  public static final class Mount {
    @OnMethodExit(suppress = Throwable.class)
    public static void onMount(
        @Advice.This Object virtualThread, @Advice.FieldValue("carrierThread") Thread carrier) {
      if (LogicalTasks.CONFIGURED) {
        LogicalTasks.onCarrier(carrier); // before the mount opens a segment that claims its pool
      }
      VirtualThreadState state = null;
      if (VirtualThreadState.usePerMountContext()) {
        ContextStore<Object, VirtualThreadState> store =
            InstrumentationContext.get(VIRTUAL_THREAD_CLASS_NAME, VIRTUAL_THREAD_STATE_CLASS_NAME);
        state = store.get(virtualThread);
      }
      if (state != null) {
        state.onMount();
      } else {
        // also a thread created without a context: its own scopes still bind the carrier
        VirtualThreadState.onMountWithoutStore();
      }
    }
  }

  public static final class Unmount {
    @OnMethodEnter(suppress = Throwable.class)
    public static void onUnmount(@Advice.This Object virtualThread) {
      if (LogicalTasks.CONFIGURED) {
        LogicalTasks.beforeUnmount(); // before the unmount swaps the thread's scopes out
      }
      if (VirtualThreadState.usePerMountContext()) {
        ContextStore<Object, VirtualThreadState> store =
            InstrumentationContext.get(VIRTUAL_THREAD_CLASS_NAME, VIRTUAL_THREAD_STATE_CLASS_NAME);
        VirtualThreadState state = store.get(virtualThread);
        if (state != null) {
          // swapping the context back leaves the carrier's profiler context bound: cleared below
          state.onUnmount();
        }
      }
      VirtualThreadState.onUnmountWithoutStore();
    }
  }

  public static final class AfterDone {
    @OnMethodEnter(suppress = Throwable.class)
    public static void onDone(@Advice.This Object virtualThread) {
      ContextStore<Object, VirtualThreadState> store =
          InstrumentationContext.get(VIRTUAL_THREAD_CLASS_NAME, VIRTUAL_THREAD_STATE_CLASS_NAME);
      VirtualThreadState state = store.remove(virtualThread);
      if (state != null) {
        state.onTerminate();
      }
    }
  }
}
