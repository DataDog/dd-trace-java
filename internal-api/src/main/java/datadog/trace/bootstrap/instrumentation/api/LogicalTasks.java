package datadog.trace.bootstrap.instrumentation.api;

import static java.util.concurrent.TimeUnit.SECONDS;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.api.Config;
import datadog.trace.api.GenericClassValue;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.annotation.Nullable;

/**
 * CPA engine: samples local traces and forks their tasks. The tracer installs it when {@code
 * dd.profiling.cpa.enabled} is set and ddprof has the hooks; with CPA off, {@link #CONFIGURED} is a
 * constant {@code false}. While no sampled trace is live, a hook costs one volatile read ({@link
 * #hasLiveTraces}); otherwise an unsampled trace costs it a context lookup and a {@code null}
 * check.
 */
public final class LogicalTasks implements LogicalTaskApi {
  /** Whether CPA is configured on; read once so disabled call sites fold away. */
  public static final boolean CONFIGURED = Config.get().isProfilingCpaEnabled();

  /** JVM-wide cap on newly sampled traces per second. */
  static final int MAX_TRACES_PER_SECOND = 10;

  private static final long WINDOW_NANOS = SECONDS.toNanos(1);
  private static final String LAMBDA_MARKER = "$$Lambda";

  private static final ClassValue<String> TASK_TYPES =
      GenericClassValue.of(type -> normalizeTypeName(type.getName()));

  private static final ClassValue<Boolean> INLINE_TYPES =
      GenericClassValue.of(type ->
          ForkJoinTask.class.isAssignableFrom(type)
              && type.getName().startsWith("java.util.stream."));

  /** Sampled traces whose local root span has not finished; a root that never finishes stays. */
  private static final AtomicInteger LIVE_TRACES = new AtomicInteger();

  private static volatile LogicalTasks active;

  final LogicalTaskSink sink;
  private final double sampleRate;
  private final int budget;
  private final long ttlNanos;
  private final AtomicLong windowStart;
  private final AtomicInteger windowCount = new AtomicInteger();
  private volatile ThreadHooks threadHooks;

  public LogicalTasks(LogicalTaskSink sink, double sampleRate, int budget, long ttlNanos) {
    this.sink = sink;
    this.sampleRate = sampleRate;
    this.budget = budget;
    this.ttlNanos = ttlNanos;
    this.windowStart = new AtomicLong(System.nanoTime());
  }

  /** Returns the installed engine, or {@code null} when CPA is off. */
  @Nullable
  public static LogicalTasks active() {
    return CONFIGURED ? active : null;
  }

  /** Returns the integration hooks: the installed engine or a no-op. */
  public static LogicalTaskApi api() {
    LogicalTasks engine = active();
    return engine != null ? engine : NOOP;
  }

  /**
   * Whether some sampled trace has not finished its local root span: one volatile read that lets
   * hooks skip unsampled traffic. Work of a trace after its root finished is not recorded.
   */
  public static boolean hasLiveTraces() {
    return CONFIGURED && LIVE_TRACES.get() > 0;
  }

  static void onTraceStarted() {
    LIVE_TRACES.incrementAndGet();
  }

  static void onTraceFinished() {
    LIVE_TRACES.decrementAndGet();
  }

  static int liveTraces() {
    return LIVE_TRACES.get();
  }

  public static void install(LogicalTasks engine) {
    active = engine;
  }

  /** Uninstalls {@code engine} if it is still the installed one. */
  public static void uninstall(LogicalTasks engine) {
    if (active == engine) {
      active = null;
    }
  }

  public long currentTicks() {
    return sink.currentTicks();
  }

  public void setCurrentTaskId(int taskId) {
    sink.setCurrentTaskId(taskId);
  }

  /**
   * Decides at local root span start whether its trace is CPA-sampled.
   *
   * @return the new trace state, or {@code null} for an unsampled trace
   */
  @Nullable
  public LogicalTraceState sampleRoot(long localRootSpanId) {
    return sampleRoot(localRootSpanId, ThreadLocalRandom.current().nextDouble(), System.nanoTime());
  }

  @Nullable
  LogicalTraceState sampleRoot(long localRootSpanId, double draw, long nowNanos) {
    if (draw >= sampleRate || !acquireRateSlot(nowNanos)) {
      return null;
    }
    return new LogicalTraceState(
        sink, localRootSpanId, nowNanos + ttlNanos, budget, sink.currentTicks());
  }

  /** Fixed one-second window; a racing reset may admit a few extra traces, which is harmless. */
  private boolean acquireRateSlot(long nowNanos) {
    long start = windowStart.get();
    if (nowNanos - start >= WINDOW_NANOS && windowStart.compareAndSet(start, nowNanos)) {
      windowCount.set(0);
    }
    return windowCount.incrementAndGet() <= MAX_TRACES_PER_SECOND;
  }

  /**
   * Emits the root task's anchor when the local root span of {@code trace} finishes, with a
   * COMPLETE edge into the root from the task that finished it on the calling thread, if not the
   * root.
   */
  public void onRootFinished(LogicalTraceState trace, long spanId, @Nullable CharSequence name) {
    ThreadHooks hooks = threadHooks;
    LogicalTask completer = hooks != null ? hooks.completingTask(trace) : null;
    trace.emitRoot(
        spanId,
        name != null ? name.toString() : "",
        completer != null ? completer.id() : 0,
        sink.currentTicks());
  }

  /**
   * Creates the pending child task that a continuation captured from {@code context} will run.
   *
   * @return the child, or {@code null} when the trace no longer records tasks
   */
  @Nullable
  public LogicalTask fork(Context context, LogicalTraceState trace) {
    if (!trace.isLive()) {
      return null;
    }
    return LogicalTask.pendingChild(taskIn(context, trace).recorded(), sink.currentTicks());
  }

  /** Returns the task {@code context} runs in, or {@code null} if its trace is not sampled. */
  @Nullable
  public static LogicalTask taskOf(Context context) {
    LogicalTraceState trace = traceOf(context);
    return trace != null ? taskIn(context, trace) : null;
  }

  private static LogicalTask taskIn(Context context, LogicalTraceState trace) {
    LogicalTask task = context.get(LogicalTask.CONTEXT_KEY);
    // a new trace started inside a task inherits the key, so check it belongs to this trace
    return task != null && task.trace == trace ? task : trace.rootTask;
  }

  @Nullable
  public static LogicalTraceState traceOf(Context context) {
    AgentSpan span = AgentSpan.fromContext(context);
    if (span == null) {
      return null;
    }
    AgentSpanContext spanContext = span.spanContext();
    AgentTraceCollector collector = spanContext != null ? spanContext.getTraceCollector() : null;
    return collector != null ? collector.getLogicalTraceState() : null;
  }

  /** Names the task carried by {@code continuation} after the object it was captured for. */
  public static void describe(ContextContinuation continuation, Object task) {
    if (CONFIGURED && continuation instanceof LogicalTask.Holder && task != null) {
      LogicalTask logicalTask = ((LogicalTask.Holder) continuation).logicalTask();
      if (logicalTask != null) {
        logicalTask.describe(TaskWrapper.getUnwrappedType(task));
      }
    }
  }

  /** Returns the id of the task carried by {@code continuation}, or 0. */
  public static int taskIdOf(ContextContinuation continuation) {
    if (CONFIGURED && continuation instanceof LogicalTask.Holder) {
      LogicalTask task = ((LogicalTask.Holder) continuation).logicalTask();
      return task != null ? task.id() : 0;
    }
    return 0;
  }

  /** Runs the task carried by {@code continuation} under its parent, e.g. for internal relays. */
  public static void inline(ContextContinuation continuation) {
    if (CONFIGURED && continuation instanceof LogicalTask.Holder) {
      LogicalTask task = ((LogicalTask.Holder) continuation).logicalTask();
      if (task != null) {
        task.inline();
      }
    }
  }

  /** Marks the readiness of the task carried by {@code continuation} unknown (it awaits inputs). */
  public static void deferReady(ContextContinuation continuation) {
    if (CONFIGURED && continuation instanceof LogicalTask.Holder) {
      LogicalTask task = ((LogicalTask.Holder) continuation).logicalTask();
      if (task != null) {
        task.deferReady();
      }
    }
  }

  /**
   * Resumes {@code continuation} for a call that cannot run its task, only hand it to an executor
   * ({@code dispatching}: its readiness is stamped now); see {@link LogicalTask.Holder}.
   */
  public static ContextScope resumeForDispatch(
      ContextContinuation continuation, boolean dispatching) {
    if (CONFIGURED && continuation instanceof LogicalTask.Holder) {
      LogicalTask.Holder holder = (LogicalTask.Holder) continuation;
      LogicalTask task = holder.logicalTask();
      if (dispatching && task != null) {
        task.markReady();
      }
      return holder.resumeForDispatch();
    }
    return continuation.resume();
  }

  /**
   * Returns {@code context} with the task carried by {@code continuation}, for work that runs the
   * captured context directly instead of resuming the continuation (virtual threads).
   */
  public static Context taskContext(
      ContextContinuation continuation, Object task, Context context) {
    if (CONFIGURED && continuation instanceof LogicalTask.Holder) {
      describe(continuation, task);
      return ((LogicalTask.Holder) continuation).taskContext();
    }
    return context;
  }

  /** Resumes the calling thread's task segment and task id after a virtual thread mounts. */
  public static void onMount() {
    LogicalTasks engine = active();
    ThreadHooks hooks = engine != null ? engine.threadHooks : null;
    if (hooks != null) {
      hooks.onMount();
    }
  }

  /** Ends the calling thread's task segment and clears its task id before it unmounts. */
  public static void onUnmount() {
    LogicalTasks engine = active();
    ThreadHooks hooks = engine != null ? engine.threadHooks : null;
    if (hooks != null) {
      hooks.onUnmount();
    }
  }

  /**
   * Ends the calling thread's open task segment before it blocks on a future, so the wait is not
   * active time. One branch while no sampled trace is live.
   *
   * @return the waiting task, to pass to {@link #endWait}, or {@code null} when nothing was ended
   */
  @Nullable
  public static LogicalTask beginWait() {
    if (!hasLiveTraces()) {
      return null;
    }
    LogicalTasks engine = active;
    ThreadHooks hooks = engine != null ? engine.threadHooks : null;
    return hooks != null ? hooks.beginWait() : null;
  }

  /** Reopens the segment of {@code waiting} once its blocking wait returned or threw. */
  public static void endWait(LogicalTask waiting) {
    LogicalTasks engine = active();
    ThreadHooks hooks = engine != null ? engine.threadHooks : null;
    if (hooks != null) {
      hooks.endWait(waiting);
    }
  }

  /** Returns the task carried by {@code continuation}, or {@code null}. */
  @Nullable
  public static LogicalTask logicalTaskOf(@Nullable ContextContinuation continuation) {
    return CONFIGURED && continuation instanceof LogicalTask.Holder
        ? ((LogicalTask.Holder) continuation).logicalTask()
        : null;
  }

  /** Binds the context manager that tracks task segments per thread. */
  public void bindThreadHooks(ThreadHooks hooks) {
    this.threadHooks = hooks;
  }

  /** Per-thread task segment tracking, implemented by the context manager. */
  public interface ThreadHooks {
    /** The calling (virtual) thread was just mounted on a carrier. */
    void onMount();

    /** The calling (virtual) thread is about to unmount from its carrier. */
    void onUnmount();

    /**
     * Returns the recorded task of {@code trace} whose work the calling thread just finished, or
     * {@code null} when the thread runs none of its tasks.
     */
    @Nullable
    LogicalTask completingTask(LogicalTraceState trace);

    /** Ends the calling thread's open segment; returns its task, or {@code null} if none. */
    @Nullable
    LogicalTask beginWait();

    /** Ends the wait {@link #beginWait} returned {@code waiting} for and reopens its segment. */
    void endWait(LogicalTask waiting);
  }

  /** Returns the stable, address-free type name recorded as {@code taskType}. */
  public static String taskType(Class<?> type) {
    return TASK_TYPES.get(type);
  }

  /** Stream subtasks are one logical step: they run under the task that started the stream. */
  static boolean runsInline(Class<?> type) {
    return INLINE_TYPES.get(type);
  }

  /**
   * Strips lambda and hidden-class suffixes, e.g. {@code Foo$$Lambda/0x1234} to {@code
   * Foo$$Lambda}.
   */
  static String normalizeTypeName(String name) {
    int lambda = name.indexOf(LAMBDA_MARKER);
    if (lambda >= 0) {
      return name.substring(0, lambda + LAMBDA_MARKER.length());
    }
    int hidden = name.indexOf('/');
    return hidden >= 0 ? name.substring(0, hidden) : name;
  }

  /**
   * Thread name without its trailing index, e.g. {@code cpu-intensive-3} to {@code cpu-intensive-}.
   */
  public static String poolIdOf(Thread thread) {
    String name = thread.getName();
    int end = name.length();
    while (end > 0 && Character.isDigit(name.charAt(end - 1))) {
      end--;
    }
    return end == name.length() ? name : name.substring(0, end);
  }

  @Override
  public int currentTaskId() {
    LogicalTask task = taskOf(Context.current());
    return task != null ? task.id() : 0;
  }

  @Override
  public int onTaskFork(Object task) {
    Context context = Context.current();
    LogicalTraceState trace = traceOf(context);
    if (trace == null || task == null) {
      return 0;
    }
    LogicalTask child = fork(context, trace);
    if (child == null) {
      return 0;
    }
    child.describe(TaskWrapper.getUnwrappedType(task));
    return child.isInline() ? 0 : child.id();
  }

  @Override
  public void onTaskComplete(int fromTaskId, int toTaskId) {
    LogicalTraceState trace = traceOf(Context.current());
    if (trace != null && toTaskId != 0) {
      trace.emitEdge(fromTaskId, toTaskId, LogicalTaskSink.COMPLETE);
    }
  }

  @Override
  public void onJoinCreate(int[] inputTaskIds, int toTaskId, boolean all) {
    LogicalTraceState trace = traceOf(Context.current());
    if (trace == null || toTaskId == 0) {
      return;
    }
    byte kind = all ? LogicalTaskSink.JOIN_AND : LogicalTaskSink.JOIN_OR;
    for (int input : inputTaskIds) {
      trace.emitEdge(input, toTaskId, kind);
    }
  }
}
