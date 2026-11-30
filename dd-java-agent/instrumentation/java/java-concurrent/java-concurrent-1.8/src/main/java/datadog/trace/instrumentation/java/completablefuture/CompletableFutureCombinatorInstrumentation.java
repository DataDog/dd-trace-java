package datadog.trace.instrumentation.java.completablefuture;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.instrumentation.java.completablefuture.CompletableFutureUniCompletionInstrumentation.COMPLETABLE_FUTURE;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.isStatic;
import static net.bytebuddy.matcher.ElementMatchers.not;

import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.LogicalFutureState;
import java.util.concurrent.CompletableFuture;
import net.bytebuddy.asm.Advice;

/**
 * CPA edges from the public {@code CompletableFuture} combinators. Stages are already CPA tasks via
 * {@link CompletableFutureUniCompletionInstrumentation}; these hooks only add COMPLETE / JOIN_AND /
 * JOIN_OR edges from their inputs, so nothing is counted twice and private relays stay hidden. An
 * input completed later reports its completer through a dependent, so {@code complete*} is not
 * hooked. Blocking {@code join} / {@code get} calls split the waiting task's segment. Each advice
 * only holds the {@link LogicalTasks#mayRunSampledTask} gate inline, so a thread that runs no
 * sampled task skips the context lookup and the combinators stay small enough for C2 to inline.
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
    transformer.applyAdvice(
        isMethod()
            .and(isPublic())
            .and(not(isStatic()))
            .and(
                namedOneOf(
                    "thenApply",
                    "thenApplyAsync",
                    "thenAccept",
                    "thenAcceptAsync",
                    "thenRun",
                    "thenRunAsync",
                    "thenCompose",
                    "thenComposeAsync",
                    "handle",
                    "handleAsync",
                    "whenComplete",
                    "whenCompleteAsync")),
        name + "$UniStage");
    transformer.applyAdvice(
        isMethod()
            .and(isPublic())
            .and(not(isStatic()))
            .and(
                namedOneOf(
                    "thenCombine",
                    "thenCombineAsync",
                    "thenAcceptBoth",
                    "thenAcceptBothAsync",
                    "runAfterBoth",
                    "runAfterBothAsync")),
        name + "$BothStage");
    transformer.applyAdvice(
        isMethod()
            .and(isPublic())
            .and(not(isStatic()))
            .and(
                namedOneOf(
                    "applyToEither",
                    "applyToEitherAsync",
                    "acceptEither",
                    "acceptEitherAsync",
                    "runAfterEither",
                    "runAfterEitherAsync")),
        name + "$EitherStage");
    transformer.applyAdvice(
        isMethod().and(isPublic()).and(not(isStatic())).and(namedOneOf("join", "get")),
        name + "$Wait");
    transformer.applyAdvice(
        isMethod().and(isPublic()).and(isStatic()).and(namedOneOf("allOf")), name + "$AllOf");
    transformer.applyAdvice(
        isMethod().and(isPublic()).and(isStatic()).and(namedOneOf("anyOf")), name + "$AnyOf");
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
   * A blocking {@code join} / {@code get} on a pending future: the waiting task's segment ends
   * before it parks and reopens after it returns, with edges from the future's producers.
   */
  public static final class Wait {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static LogicalTask enter(@Advice.This CompletableFuture<?> future) {
      return LogicalTasks.mayRunSampledTask() && !future.isDone() ? LogicalTasks.beginWait() : null;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(
        @Advice.Enter LogicalTask waiting, @Advice.This CompletableFuture<?> future) {
      if (waiting != null) {
        LogicalFutureState.onWaitEnd(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class),
            future,
            waiting);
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
