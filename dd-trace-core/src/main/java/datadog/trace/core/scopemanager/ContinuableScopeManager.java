package datadog.trace.core.scopemanager;

import static datadog.trace.api.ConfigDefaults.DEFAULT_ASYNC_PROPAGATING;
import static datadog.trace.api.telemetry.LogCollector.SEND_TELEMETRY;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan;
import static datadog.trace.core.scopemanager.ContinuableScope.CONTEXT;
import static datadog.trace.core.scopemanager.ContinuableScope.INSTRUMENTATION;
import static datadog.trace.core.scopemanager.ContinuableScope.ITERATION;
import static datadog.trace.core.scopemanager.ContinuableScope.MANUAL;
import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextHandle;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.logging.RatelimitedLogger;
import datadog.trace.api.Config;
import datadog.trace.api.Stateful;
import datadog.trace.api.scopemanager.ExtendedScopeListener;
import datadog.trace.api.scopemanager.ScopeListener;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTraceCollector;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.api.LogicalTraceState;
import datadog.trace.bootstrap.instrumentation.api.NoopContinuation;
import datadog.trace.bootstrap.instrumentation.api.NoopScope;
import datadog.trace.bootstrap.instrumentation.api.ProfilerContext;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.util.AgentTaskScheduler;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The primary ScopeManager. This class has ownership of the core ThreadLocal containing the
 * currently active Scope. Such scopes can be suspended with a Continuation to prevent the trace
 * from being reported even if all related spans are finished. It also delegates to other
 * ScopeInterceptors to provide additional functionality.
 */
public final class ContinuableScopeManager implements LogicalTasks.ThreadHooks {

  static final Logger log = LoggerFactory.getLogger(ContinuableScopeManager.class);
  static final RatelimitedLogger ratelimitedLog = new RatelimitedLogger(log, 1, MINUTES);

  private static final NoopContinuation ROOT_CONTINUATION = NoopContinuation.INSTANCE;
  private static final NoopScope INVALID_SCOPE = NoopScope.INSTANCE;

  static final long iterationKeepAlive =
      SECONDS.toMillis(Config.get().getScopeIterationKeepAlive());
  volatile ConcurrentMap<ScopeStack, ContinuableScope> rootIterationScopes;
  final List<ScopeListener> scopeListeners;
  final List<ExtendedScopeListener> extendedScopeListeners;
  final boolean strictMode;
  private final ScopeStackThreadLocal tlsScopeStack;
  private final int depthLimit;
  final HealthMetrics healthMetrics;
  private final ProfilingContextIntegration profilingContextIntegration;
  private final boolean profilingEnabled;
  private final boolean hasDepthLimit;

  /**
   * Constructor with NOOP Profiling and HealthMetrics implementations.
   *
   * @param depthLimit The maximum scope depth limit, <code>0</code> for unlimited.
   * @param strictMode Whether check if the closed spans are the active ones or not.
   */
  public ContinuableScopeManager(final int depthLimit, final boolean strictMode) {
    this(depthLimit, strictMode, ProfilingContextIntegration.NoOp.INSTANCE, HealthMetrics.NO_OP);
  }

  /**
   * Default constructor.
   *
   * @param depthLimit The maximum scope depth limit, <code>0</code> for unlimited.
   * @param strictMode Whether check if the closed spans are the active ones or not.
   */
  public ContinuableScopeManager(
      final int depthLimit,
      final boolean strictMode,
      final ProfilingContextIntegration profilingContextIntegration,
      final HealthMetrics healthMetrics) {
    this.depthLimit = depthLimit == 0 ? Integer.MAX_VALUE : depthLimit;
    this.hasDepthLimit = this.depthLimit < Integer.MAX_VALUE;
    this.strictMode = strictMode;
    this.scopeListeners = new CopyOnWriteArrayList<>();
    this.extendedScopeListeners = new CopyOnWriteArrayList<>();
    this.healthMetrics = healthMetrics;
    this.tlsScopeStack = new ScopeStackThreadLocal(profilingContextIntegration);
    this.profilingContextIntegration = profilingContextIntegration;
    this.profilingEnabled =
        !(profilingContextIntegration instanceof ProfilingContextIntegration.NoOp);
  }

  public ContextScope activateSpan(final AgentSpan span) {
    return activate(span, INSTRUMENTATION, true, DEFAULT_ASYNC_PROPAGATING);
  }

  public ContextScope activateManualSpan(final AgentSpan span) {
    return activate(span, MANUAL, false, /* ignored */ false);
  }

  private ContextScope activate(
      final AgentSpan span,
      final byte source,
      final boolean overrideAsyncPropagation,
      final boolean isAsyncPropagating) {
    if (span == null) {
      log.debug(SEND_TELEMETRY, "Attempted to activate a null span.  Returning NoopScope.");
      return INVALID_SCOPE;
    }

    ScopeStack scopeStack = scopeStack();

    final ContinuableScope top = scopeStack.top;
    if (top != null && span.equals(top.span())) {
      top.incrementReferences();
      return top;
    }

    // DQH - This check could go before the check above, since depth limit checking is fast
    if (hasDepthLimit) {
      final int currentDepth = scopeStack.depth();
      if (depthLimit <= currentDepth) {
        healthMetrics.onScopeStackOverflow();
        log.debug("Scope depth limit exceeded ({}).  Returning NoopScope.", currentDepth);
        return INVALID_SCOPE;
      }
    }

    // Inherit the async propagation from the active scope unless the value is overridden
    boolean asyncPropagation =
        overrideAsyncPropagation
            ? isAsyncPropagating
            : top != null ? top.isAsyncPropagating() : DEFAULT_ASYNC_PROPAGATING;

    Context context = top != null ? top.context.with(span) : span;
    if (LogicalTasks.CONFIGURED) {
      context = scopeStack.withLogicalTask(context);
    }

    final ContinuableScope scope =
        new ContinuableScope(this, context, source, asyncPropagation, createScopeState(context));
    scopeStack.push(scope);
    healthMetrics.onActivateScope();

    return scope;
  }

  private ContextScope activate(final Context context) {
    ScopeStack scopeStack = scopeStack();

    final ContinuableScope top = scopeStack.top;
    if (top != null && top.context.equals(context)) {
      top.incrementReferences();
      return top;
    }

    // DQH - This check could go before the check above, since depth limit checking is fast
    if (hasDepthLimit) {
      final int currentDepth = scopeStack.depth();
      if (depthLimit <= currentDepth) {
        healthMetrics.onScopeStackOverflow();
        log.debug("Scope depth limit exceeded ({}).  Returning NoopScope.", currentDepth);
        return INVALID_SCOPE;
      }
    }

    assert context != null;
    Context activation = LogicalTasks.CONFIGURED ? scopeStack.withLogicalTask(context) : context;

    final ContinuableScope scope =
        new ContinuableScope(
            this, activation, CONTEXT, DEFAULT_ASYNC_PROPAGATING, createScopeState(activation));
    scopeStack.push(scope);
    healthMetrics.onActivateScope();

    return scope;
  }

  /**
   * Activates a scope for the given {@link ScopeContinuation}.
   *
   * @param continuation {@code null} if a continuation is re-used
   */
  ContinuableScope continueSpan(
      final ScopeContinuation continuation, final Context context, final byte source) {
    ScopeStack scopeStack = scopeStack();

    // optimization: if the top scope is already keeping the same span alive
    // then re-use that scope (avoids allocation) and cancel the continuation
    final ContinuableScope top = scopeStack.top;
    if (top != null && top.context.equals(context)) {
      top.incrementReferences();
      if (continuation != null) {
        continuation.cancelFromContinuedScopeClose();
      }
      return top;
    }

    Stateful scopeState = createScopeState(context);
    final ContinuableScope scope;
    if (continuation != null) {
      scope = new ContinuingScope(this, context, source, true, continuation, scopeState);
    } else {
      scope = new ContinuableScope(this, context, source, true, scopeState);
    }
    scopeStack.push(scope);

    return scope;
  }

  public boolean isCaptureEnabled() {
    ContinuableScope activeScope = scopeStack().active();
    return activeScope == null || activeScope.isAsyncPropagating();
  }

  public void setCaptureEnabled(boolean enabled) {
    ContinuableScope activeScope = scopeStack().active();
    if (activeScope != null) {
      activeScope.setAsyncPropagation(enabled);
    }
  }

  public void closePrevious(final boolean finishSpan) {
    ScopeStack scopeStack = scopeStack();

    // close any immediately previous iteration scope
    final ContinuableScope top = scopeStack.top;
    if (top != null && top.source() == ITERATION) {
      if (iterationKeepAlive > 0) { // skip depth check because cancelling is cheap
        cancelRootIterationScopeCleanup(scopeStack, top);
      }
      top.close();
      scopeStack.cleanup();
      AgentSpan span = top.span();
      if (finishSpan && span != null) {
        span.finishWithEndToEnd();
      }
    }
  }

  public ContextScope activateNext(final AgentSpan span) {
    ScopeStack scopeStack = scopeStack();

    final int currentDepth = scopeStack.depth();
    if (hasDepthLimit && depthLimit <= currentDepth) {
      healthMetrics.onScopeStackOverflow();
      log.debug("Scope depth limit exceeded ({}).  Returning NoopScope.", currentDepth);
      return INVALID_SCOPE;
    }

    assert span != null;

    final ContinuableScope top = scopeStack.top;

    boolean asyncPropagation = top != null ? top.isAsyncPropagating() : DEFAULT_ASYNC_PROPAGATING;

    final ContinuableScope scope =
        new ContinuableScope(this, span, ITERATION, asyncPropagation, createScopeState(span));

    if (iterationKeepAlive > 0 && currentDepth == 0) {
      // no surrounding scope to aid cleanup, so use background task instead
      scheduleRootIterationScopeCleanup(scopeStack, scope);
    }

    scopeStack.push(scope);

    return scope;
  }

  public ContextScope active() {
    return scopeStack().active();
  }

  public void checkpointActiveForRollback() {
    ContinuableScope active = scopeStack().active();
    if (active != null) {
      active.checkpoint();
    }
  }

  public void rollbackActiveToCheckpoint() {
    ContinuableScope active;
    while ((active = scopeStack().active()) != null) {
      if (active.rollback()) {
        active.close();
      } else {
        break; // stop at the most recent checkpointed scope
      }
    }
  }

  public AgentSpan activeSpan() {
    final ContinuableScope active = scopeStack().active();
    return active == null ? null : active.span();
  }

  /** Attach a listener to scope activation events */
  public void addScopeListener(final ScopeListener listener) {
    if (listener instanceof ExtendedScopeListener) {
      addExtendedScopeListener((ExtendedScopeListener) listener);
    } else {
      scopeListeners.add(listener);
      log.debug("Added scope listener {}", listener);
      AgentSpan activeSpan = activeSpan();
      if (activeSpan != null) {
        // Notify the listener about the currently active scope
        listener.afterScopeActivated();
      }
    }
  }

  private void addExtendedScopeListener(final ExtendedScopeListener listener) {
    extendedScopeListeners.add(listener);
    log.debug("Added scope listener {}", listener);
    AgentSpan activeSpan = activeSpan();
    if (activeSpan != null && activeSpan != noopSpan()) {
      // Notify the listener about the currently active scope
      listener.afterScopeActivated(activeSpan.getTraceId(), activeSpan.getSpanId());
    }
  }

  private Stateful createScopeState(Context context) {
    if (!profilingEnabled) {
      return Stateful.DEFAULT;
    }
    // currently this just manages things the profiler has to do per scope, but could be expanded
    // to encapsulate other scope lifecycle activities
    // FIXME DDSpanContext is always a ProfilerContext anyway...
    AgentSpan span = AgentSpan.fromContext(context);
    if (span != null && span.spanContext() instanceof ProfilerContext) {
      return profilingContextIntegration.newScopeState((ProfilerContext) span.spanContext());
    }
    return Stateful.DEFAULT;
  }

  ScopeStack scopeStack() {
    return this.tlsScopeStack.get();
  }

  public Context currentContext() {
    final ContinuableScope active = scopeStack().active();
    return active == null ? Context.root() : active.context;
  }

  public ContextScope attach(@Nonnull Context context) {
    return activate(context);
  }

  public ContextHandle checkpoint(@Nonnull Context context) {
    ScopeStack stack = scopeStack();
    ContinuableScope active = stack.active();
    return active != null && active.context == context
        ? new ScopeCheckpoint(stack, active)
        : context;
  }

  public ContextHandle swap(@Nonnull ContextHandle handle) {
    ScopeStack oldStack = tlsScopeStack.get();
    ContinuableScope oldScope = oldStack.top;

    ScopeStack newStack = null;
    Context context = null;
    boolean captureEnabled = true;
    if (handle instanceof ScopeContext) {
      // restore previously swapped context stack
      newStack = ((ScopeContext) handle).restore(profilingContextIntegration);
    } else if (handle instanceof Context) {
      context = (Context) handle;
    } else {
      ScopeCheckpoint saved = (ScopeCheckpoint) handle;
      context = saved.scope.context;
      captureEnabled = saved.scope.isAsyncPropagating();
      // Start with a separate stack. Reuse the caller's stack when returning to its active scope.
      if ((oldScope == null || oldScope.context != context)
          && saved.thread == Thread.currentThread()
          && saved.stack.active() == saved.scope
          && saved.scope.alive()) {
        newStack = saved.stack;
      }
    }
    if (newStack == null) {
      newStack = new ScopeStack(profilingContextIntegration);
      if (context != Context.root()) {
        newStack.top =
            new ContinuableScope(this, context, CONTEXT, captureEnabled, createScopeState(context));
      }
    }

    tlsScopeStack.set(newStack);
    ContinuableScope newScope = newStack.top;
    if (oldScope != newScope && newScope != null) {
      newScope.beforeActivated();
      newScope.afterActivated();
    }
    if (LogicalTasks.CONFIGURED && oldStack != newStack) {
      newStack.takeOverLogicalTask(oldStack);
    }

    return new ScopeContext(oldStack);
  }

  @Override
  public void onMount() {
    scopeStack().syncLogicalTask();
  }

  @Override
  public void beforeUnmount() {
    scopeStack().blockInClientCall();
  }

  @Override
  public void onUnmount() {
    scopeStack().suspendLogicalTask();
  }

  @Override
  public LogicalTask completingTask(LogicalTraceState trace) {
    return scopeStack().completingTask(trace);
  }

  @Override
  public LogicalTask reattachingTask(Context context, LogicalTraceState trace) {
    return scopeStack().reattachingTask(context, trace);
  }

  @Override
  public LogicalTask beginWait() {
    return scopeStack().beginWait();
  }

  @Override
  public void endWait(LogicalTask waiting) {
    scopeStack().endWait(waiting);
  }

  @Override
  public LogicalTask openSegmentTask() {
    return scopeStack().openSegmentTask();
  }

  @Override
  public void splitOpenSegment(
      LogicalTask waiting, long parkTicks, @Nullable LogicalTask unparker) {
    scopeStack().splitOpenSegment(waiting, parkTicks, unparker);
  }

  @Override
  public boolean endCallerWait(LogicalTask call) {
    return scopeStack().endCallerWait(call);
  }

  public ContextContinuation capture(@Nonnull Context context) {
    if (context == Context.root()) {
      return ROOT_CONTINUATION;
    }

    // respect async propagation flag for any capture requests
    ContinuableScope activeScope = scopeStack().active();
    if (activeScope != null && !activeScope.isAsyncPropagating()) {
      return ROOT_CONTINUATION;
    }
    AgentSpan span = AgentSpan.fromContext(context);
    AgentTraceCollector traceCollector;
    if (span != null) {
      traceCollector = span.spanContext().getTraceCollector();
    } else {
      traceCollector = AgentTracer.NoopAgentTraceCollector.INSTANCE;
    }
    if (LogicalTasks.CONFIGURED) {
      LogicalTask task = forkLogicalTask(context, traceCollector);
      if (task != null) {
        return new LogicalScopeContinuation(this, context, CONTEXT, traceCollector, task)
            .register();
      }
    }
    return new ScopeContinuation(this, context, CONTEXT, traceCollector).register();
  }

  private static LogicalTask forkLogicalTask(Context context, AgentTraceCollector collector) {
    LogicalTasks engine = LogicalTasks.active();
    LogicalTraceState trace = engine != null ? collector.getLogicalTraceState() : null;
    return trace != null ? engine.fork(context, trace) : null;
  }

  /** Saves a context and the caller's scope boundary for a later swap. */
  private static final class ScopeCheckpoint implements ContextHandle {
    final Thread thread = Thread.currentThread();
    final ScopeStack stack;
    final ContinuableScope scope;

    ScopeCheckpoint(ScopeStack stack, ContinuableScope scope) {
      this.stack = stack;
      this.scope = scope;
    }

    @Override
    @Nullable
    public <T> T get(@Nonnull ContextKey<T> key) {
      return scope.context.get(key);
    }
  }

  static final class ScopeStackThreadLocal extends ThreadLocal<ScopeStack> {

    private final ProfilingContextIntegration profilingContextIntegration;

    ScopeStackThreadLocal(ProfilingContextIntegration profilingContextIntegration) {
      this.profilingContextIntegration = profilingContextIntegration;
    }

    @Override
    protected ScopeStack initialValue() {
      return new ScopeStack(profilingContextIntegration);
    }
  }

  private void scheduleRootIterationScopeCleanup(ScopeStack scopeStack, ContinuableScope scope) {
    if (rootIterationScopes == null) {
      synchronized (this) {
        if (rootIterationScopes == null) {
          rootIterationScopes = new ConcurrentHashMap<>();
          RootIterationCleaner.scheduleFor(rootIterationScopes);
        }
      }
    }
    rootIterationScopes.put(scopeStack, scope);
  }

  private void cancelRootIterationScopeCleanup(ScopeStack scopeStack, ContinuableScope scope) {
    if (rootIterationScopes != null) {
      rootIterationScopes.remove(scopeStack, scope);
    }
  }

  /**
   * Background task to clean-up scopes from overdue root iterations that have no surrounding scope.
   */
  private static final class RootIterationCleaner
      implements AgentTaskScheduler.Task<Map<ScopeStack, ContinuableScope>> {
    private static final RootIterationCleaner CLEANER = new RootIterationCleaner();

    public static void scheduleFor(Map<ScopeStack, ContinuableScope> rootIterationScopes) {
      long period = Math.min(iterationKeepAlive, 10_000);
      AgentTaskScheduler.get()
          .scheduleAtFixedRate(
              CLEANER, rootIterationScopes, iterationKeepAlive, period, TimeUnit.MILLISECONDS);
    }

    @Override
    public void run(Map<ScopeStack, ContinuableScope> rootIterationScopes) {
      Iterator<Map.Entry<ScopeStack, ContinuableScope>> itr =
          rootIterationScopes.entrySet().iterator();

      long cutOff = System.currentTimeMillis() - iterationKeepAlive;

      while (itr.hasNext()) {
        Map.Entry<ScopeStack, ContinuableScope> entry = itr.next();

        ScopeStack scopeStack = entry.getKey();
        ContinuableScope rootScope = entry.getValue();

        if (!rootScope.alive()) { // no need to track this anymore
          itr.remove();
        } else {
          AgentSpan span = rootScope.span();
          if (span != null && NANOSECONDS.toMillis(span.getStartTime()) < cutOff) {
            // mark scope as overdue to allow cleanup and avoid further spans being attached
            scopeStack.overdueRootScope = rootScope;
            span.finishWithEndToEnd();
            itr.remove();
          }
        }
      }
    }
  }
}
