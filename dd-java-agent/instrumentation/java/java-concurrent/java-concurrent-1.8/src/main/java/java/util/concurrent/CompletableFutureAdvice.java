package java.util.concurrent;

import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.rootContext;
import static java.util.concurrent.CompletableFuture.ASYNC;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.ConcurrentState;
import datadog.trace.bootstrap.instrumentation.java.concurrent.LogicalFutureState;
import datadog.trace.bootstrap.instrumentation.java.concurrent.SkipCompletableFutureContextCapture;
import java.util.concurrent.CompletableFuture.UniCompletion;
import net.bytebuddy.asm.Advice;

// This class is put into java.util.concurrent to allow access to package private classes.
public final class CompletableFutureAdvice {

  public static final class UniCallbackConstructor {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void afterInit(
        @Advice.This UniCompletion zis, @Advice.FieldValue("fn") Object callback) {
      Context context = currentContext();
      if (zis.isLive()
          && context != rootContext()
          && !(callback instanceof SkipCompletableFutureContextCapture)) {
        ContextStore<UniCompletion, ConcurrentState> contextStore =
            InstrumentationContext.get(UniCompletion.class, ConcurrentState.class);
        ConcurrentState state = ConcurrentState.captureContinuation(contextStore, zis, context);
        if (LogicalTasks.CONFIGURED && state != null && state.carriesLogicalTask()) {
          // the stage's CPA task is named after the callback and produces the dependent future
          state.describeLogicalTask(callback);
          int taskId = state.logicalTaskId();
          if (taskId != 0) {
            // a stage built on completed inputs is dispatched now; any other is stamped when
            // tryFire dispatches it, or stays unknown (0) when it runs inline
            boolean immediate =
                zis.executor == null
                    && zis.src != null
                    && zis.src.result != null
                    && (!(zis instanceof CompletableFuture.BiCompletion)
                        || ((CompletableFuture.BiCompletion) zis).snd.result != null);
            if (!immediate) {
              state.deferLogicalTaskReadiness();
            }
            LogicalFutureState.recordStage(
                InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class),
                zis.dep,
                taskId,
                zis);
          }
        }
      }
    }

    private static void muzzleCheck(final UniCompletion callback) {
      callback.exec();
    }
  }

  public static final class UniConstructor {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void afterInit(@Advice.This UniCompletion zis) {
      Context context = currentContext();
      if (zis.isLive() && context != rootContext()) {
        ContextStore<UniCompletion, ConcurrentState> contextStore =
            InstrumentationContext.get(UniCompletion.class, ConcurrentState.class);
        ConcurrentState state = ConcurrentState.captureContinuation(contextStore, zis, context);
        if (LogicalTasks.CONFIGURED && state != null && state.carriesLogicalTask()) {
          // callback-less relays (allOf, anyOf, thenCompose) are not CPA tasks of their own
          state.inlineLogicalTask();
          if (zis instanceof CompletableFuture.UniRelay && LogicalTasks.hasLiveTraces()) {
            LogicalFutureState.recordRelay(
                InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class),
                zis.dep,
                zis.src);
          }
        }
      }
    }

    private static void muzzleCheck(final UniCompletion callback) {
      callback.exec();
    }
  }

  /**
   * {@code thenApply}-like stage: on a source done at entry the JDK runs the callback inline and
   * builds no {@code UniCompletion}, so the stage has no CPA task and {@code onStage} has no edge
   * to emit. A set {@code result} is never cleared ({@code obtrude*} only replaces it), so a source
   * done at entry is still done when the JDK reads it.
   */
  public static final class InlineUniStage {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static boolean enter(@Advice.This CompletableFuture<?> source) {
      return LogicalTasks.CONFIGURED && source.result != null;
    }

    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.Enter boolean inline,
        @Advice.This CompletableFuture<?> source,
        @Advice.Return Object dependent) {
      if (!inline && LogicalTasks.mayRunSampledTask()) {
        LogicalFutureState.onStage(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class),
            source,
            null,
            dependent,
            true);
      }
    }
  }

  /**
   * {@code thenCombine}-like stage: inline when both inputs are done at entry. Only an exact {@code
   * CompletableFuture} other input counts, since a subclass can override {@code
   * toCompletableFuture} to hand the JDK a pending future.
   */
  public static final class InlineBothStage {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static boolean enter(
        @Advice.This CompletableFuture<?> source, @Advice.Argument(0) Object other) {
      return LogicalTasks.CONFIGURED
          && source.result != null
          && other != null
          && other.getClass() == CompletableFuture.class
          && ((CompletableFuture<?>) other).result != null;
    }

    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.Enter boolean inline,
        @Advice.This CompletableFuture<?> source,
        @Advice.Argument(0) Object other,
        @Advice.Return Object dependent) {
      if (!inline && LogicalTasks.mayRunSampledTask()) {
        LogicalFutureState.onStage(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class),
            source,
            other,
            dependent,
            true);
      }
    }
  }

  /** {@code applyToEither}-like stage: inline when either input is done at entry. */
  public static final class InlineEitherStage {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static boolean enter(
        @Advice.This CompletableFuture<?> source, @Advice.Argument(0) Object other) {
      return LogicalTasks.CONFIGURED
          && (source.result != null
              || (other != null
                  && other.getClass() == CompletableFuture.class
                  && ((CompletableFuture<?>) other).result != null));
    }

    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void exit(
        @Advice.Enter boolean inline,
        @Advice.This CompletableFuture<?> source,
        @Advice.Argument(0) Object other,
        @Advice.Return Object dependent) {
      if (!inline && LogicalTasks.mayRunSampledTask()) {
        LogicalFutureState.onStage(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class),
            source,
            other,
            dependent,
            false);
      }
    }
  }

  public static final class UniSubTryFire {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope enter(
        @Advice.This UniCompletion zis,
        @Advice.Argument(0) int mode,
        @Advice.Local("hadExecutor") boolean hadExecutor,
        @Advice.Local("wasClaimed") boolean wasClaimed,
        @Advice.Local("wasLive") boolean wasLive) {
      hadExecutor = zis.executor != null;
      wasClaimed = zis.getForkJoinTaskTag() == 1;
      wasLive = zis.isLive();
      // If this UniCompletion is not live, then we don't need to activate a span
      if (!wasLive) {
        return null;
      }
      ContextStore<UniCompletion, ConcurrentState> contextStore =
          InstrumentationContext.get(UniCompletion.class, ConcurrentState.class);
      if (!LogicalTasks.CONFIGURED || mode == ASYNC) {
        return ConcurrentState.activateAndContinueContinuation(contextStore, zis);
      }
      ConcurrentState state = contextStore.get(zis);
      if (state == null) {
        return null;
      }
      // only a CPA task needs the dispatch check: other continuations resume either way
      if (state.carriesLogicalTask()) {
        // this thread fires the stage: the edge from the task that completed its input comes first
        LogicalFutureState.onDependentFire(
            InstrumentationContext.get(CompletableFuture.class, LogicalFutureState.class), zis.dep);
        // JDK 8 fires a stage once at registration, while its inputs are still pending; read src
        // and snd once, since a thread firing the same stage concurrently nulls them
        CompletableFuture<?> src = zis.src;
        CompletableFuture<?> snd =
            zis instanceof CompletableFuture.BiCompletion
                ? ((CompletableFuture.BiCompletion) zis).snd
                : null;
        boolean pending =
            src != null
                && src.result == null
                && (!(zis instanceof CompletableFuture.BiCompletion)
                    || snd == null
                    || snd.result == null);
        if (hadExecutor || wasClaimed || pending) {
          // this call cannot run the callback, at most claim it and hand it to its executor
          return state.activateForDispatch(hadExecutor && !wasClaimed && !pending);
        }
      }
      return state.activateAndContinueContinuation();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(
        @Advice.Enter ContextScope scope,
        @Advice.Thrown final Throwable throwable,
        @Advice.This UniCompletion zis,
        @Advice.Argument(0) int mode,
        @Advice.Local("hadExecutor") boolean hadExecutor,
        @Advice.Local("wasClaimed") boolean wasClaimed,
        @Advice.Local("wasLive") boolean wasLive) {
      // If it wasn't live when we entered, then do nothing
      if (!wasLive) {
        return;
      }
      // Try to clean up if the CompletableFuture has been completed.
      //
      // 1) If the mode is ASYNC, it means that someone else has claimed the
      // task for us, and we have run it to completion.
      // 2) We have claimed the task and we will not mark it as finished since we will
      // hand off to a `UniRelay` which can happen in `uniCompose`.
      // 3) If `isLive` is false, then either we or someone else just completed the task.
      ContextStore<UniCompletion, ConcurrentState> contextStore = null;
      boolean claimed = !wasClaimed && !hadExecutor && zis.getForkJoinTaskTag() == 1;
      if (mode == ASYNC || (mode < ASYNC && claimed) || !zis.isLive()) {
        contextStore = InstrumentationContext.get(UniCompletion.class, ConcurrentState.class);
        ConcurrentState.cancelAndClearContinuation(contextStore, zis);
      }
      if (scope != null || throwable != null) {
        if (contextStore == null) {
          contextStore = InstrumentationContext.get(UniCompletion.class, ConcurrentState.class);
        }
        ConcurrentState.closeScope(contextStore, zis, scope, throwable);
      }
    }

    private static void muzzleCheck(final UniCompletion callback) {
      callback.exec();
    }
  }
}
