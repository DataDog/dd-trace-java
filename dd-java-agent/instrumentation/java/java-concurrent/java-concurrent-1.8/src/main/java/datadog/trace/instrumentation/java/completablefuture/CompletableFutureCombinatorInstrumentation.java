package datadog.trace.instrumentation.java.completablefuture;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.instrumentation.java.completablefuture.CompletableFutureUniCompletionInstrumentation.ADVICE_BASE;
import static datadog.trace.instrumentation.java.completablefuture.CompletableFutureUniCompletionInstrumentation.COMPLETABLE_FUTURE;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPrivate;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.isStatic;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.LogicalFutureState;
import java.util.concurrent.CompletableFuture;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * CPA edges from the public {@code CompletableFuture} combinators. Stages are already CPA tasks via
 * {@link CompletableFutureUniCompletionInstrumentation}; these hooks only add COMPLETE / JOIN_AND /
 * JOIN_OR edges from their inputs, so nothing is counted twice and private relays stay hidden. An
 * input completed later reports its completer through a dependent; {@code complete*} only names the
 * completer for a dependent that the woken waiter runs itself ({@link CompleteEntry}). A {@code
 * join} / {@code get} that waits splits the waiting task's segment; it is hooked in the private
 * methods only the pending path calls, so a done future runs no advice. Each stage advice only
 * holds the {@link LogicalTasks#mayRunSampledTask} gate inline, so a thread that runs no sampled
 * task skips the context lookup and the combinators stay small enough for C2 to inline. Non-async
 * stages on inputs done at entry skip the gate too ({@code CompletableFutureAdvice}).
 */
public final class CompletableFutureCombinatorInstrumentation
    implements Instrumenter.ForBootstrap, Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  @Override
  public String instrumentedType() {
    return COMPLETABLE_FUTURE;
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    String name = getClass().getName();
    String inline = ADVICE_BASE + "Inline";
    // a non-async stage whose inputs are done at entry runs inline and needs no gate
    transformer.applyAdvice(
        publicMethod(
            "thenApply",
            "thenAccept",
            "thenRun",
            "handle",
            "whenComplete",
            "exceptionally",
            "exceptionallyCompose"),
        inline + "UniStage");
    transformer.applyAdvice(
        publicMethod(
            "thenApplyAsync",
            "thenAcceptAsync",
            "thenRunAsync",
            "thenCompose",
            "thenComposeAsync",
            "handleAsync",
            "whenCompleteAsync",
            "exceptionallyAsync",
            "exceptionallyComposeAsync"),
        name + "$UniStage");
    transformer.applyAdvice(
        publicMethod("thenCombine", "thenAcceptBoth", "runAfterBoth"), inline + "BothStage");
    transformer.applyAdvice(
        publicMethod("thenCombineAsync", "thenAcceptBothAsync", "runAfterBothAsync"),
        name + "$BothStage");
    transformer.applyAdvice(
        publicMethod("applyToEither", "acceptEither", "runAfterEither"), inline + "EitherStage");
    transformer.applyAdvice(
        publicMethod("applyToEitherAsync", "acceptEitherAsync", "runAfterEitherAsync"),
        name + "$EitherStage");
    // JDK 9+: a relay completes with its source and has no callback, so it is no stage
    transformer.applyAdvice(publicMethod("copy", "minimalCompletionStage"), name + "$Copy");
    transformer.applyAdvice(pendingWaitMethods(), name + "$Wait");
    transformer.applyAdvice(
        publicMethod(
            "complete", "completeExceptionally", "obtrudeValue", "obtrudeException", "cancel"),
        name + "$CompleteEntry");
    transformer.applyAdvice(
        isMethod().and(isPublic()).and(isStatic()).and(namedOneOf("allOf")), name + "$AllOf");
    transformer.applyAdvice(
        isMethod().and(isPublic()).and(isStatic()).and(namedOneOf("anyOf")), name + "$AnyOf");
  }

  private static ElementMatcher<MethodDescription> publicMethod(String... names) {
    return isMethod().and(isPublic()).and(not(isStatic())).and(namedOneOf(names));
  }

  /**
   * {@code waitingGet(boolean)} and {@code timedGet(long)}: {@code join} and both {@code get} call
   * them only when the result is not set (JDK 8 to 27). A JDK without them keeps no wait hook.
   */
  public static ElementMatcher.Junction<MethodDescription> pendingWaitMethods() {
    ElementMatcher.Junction<MethodDescription> privateWait =
        isMethod().and(isPrivate()).and(not(isStatic())).and(returns(Object.class));
    return privateWait
        .and(named("waitingGet"))
        .and(takesArguments(boolean.class))
        .or(privateWait.and(named("timedGet")).and(takesArguments(long.class)));
  }

  /**
   * {@code copy()} and {@code minimalCompletionStage()}: a source done at the call gets no {@code
   * UniRelay}, so the copy would take its stages' input edge from 0 instead of the source's
   * producer. A pending source's relay is recorded again, to the same state.
   */
  public static final class Copy {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(@Advice.This CompletableFuture<?> source, @Advice.Return Object copy) {
      if (LogicalTasks.mayRunSampledTask() && copy instanceof CompletableFuture) {
        LogicalFutureState.recordRelay(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class),
            (CompletableFuture<?>) copy,
            source);
      }
    }
  }

  public static final class UniStage {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This CompletableFuture<?> source, @Advice.Return Object dependent) {
      if (LogicalTasks.mayRunSampledTask()) {
        LogicalFutureState.onStage(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class),
            source,
            null,
            dependent,
            true);
      }
    }
  }

  public static final class BothStage {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This CompletableFuture<?> source,
        @Advice.Argument(0) Object other,
        @Advice.Return Object dependent) {
      if (LogicalTasks.mayRunSampledTask()) {
        LogicalFutureState.onStage(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class),
            source,
            other,
            dependent,
            true);
      }
    }
  }

  public static final class EitherStage {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.This CompletableFuture<?> source,
        @Advice.Argument(0) Object other,
        @Advice.Return Object dependent) {
      if (LogicalTasks.mayRunSampledTask()) {
        LogicalFutureState.onStage(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class),
            source,
            other,
            dependent,
            false);
      }
    }
  }

  /**
   * A blocking {@code join} / {@code get} on a pending future ({@link #pendingWaitMethods}): the
   * waiting task's segment ends before it parks and reopens after it returns, with edges from the
   * future's producers; a promise nothing describes gets its edge from the task that completes it.
   * A traced platform thread is not counted in its root's {@code activeCount} meanwhile.
   */
  public static final class Wait {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static Object enter(@Advice.This CompletableFuture<?> future) {
      // done since join / get read the result: it returns at once, so no thread lookup
      Object wait = LogicalTasks.CONFIGURED && !future.isDone() ? LogicalTasks.enterWait() : null;
      if (wait instanceof LogicalTask) {
        return LogicalFutureState.onWaitStart(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class),
            future,
            (LogicalTask) wait);
      }
      return wait;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(@Advice.Enter Object wait, @Advice.This CompletableFuture<?> future) {
      if (wait != null) {
        LogicalTask waiting = LogicalFutureState.waitingTask(wait);
        LogicalTasks.exitWait(waiting != null ? waiting : wait);
        if (waiting != null) {
          LogicalFutureState.onWaitEnd(
              InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class),
              future,
              wait);
        }
      }
    }
  }

  /**
   * Entry of a completion of a promise: names the completing task before the future's result is
   * set, which no thread can observe earlier. The JDK wakes a blocked waiter before the completer
   * has run the dependents behind it, so the waiter can run the Waiter that must name the completer
   * itself.
   */
  public static final class CompleteEntry {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void enter(@Advice.This CompletableFuture<?> future) {
      if (LogicalTasks.mayRunSampledTask()) {
        LogicalFutureState.onCompleteEnter(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class), future);
      }
    }
  }

  public static final class AllOf {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.Argument(0) CompletableFuture<?>[] inputs,
        @Advice.Return CompletableFuture<?> joined) {
      if (LogicalTasks.mayRunSampledTask()) {
        LogicalFutureState.onJoin(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class),
            inputs,
            joined,
            true);
      }
    }
  }

  public static final class AnyOf {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.Argument(0) CompletableFuture<?>[] inputs,
        @Advice.Return CompletableFuture<Object> joined) {
      if (LogicalTasks.mayRunSampledTask()) {
        LogicalFutureState.onJoin(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class),
            inputs,
            joined,
            false);
      }
    }
  }
}
