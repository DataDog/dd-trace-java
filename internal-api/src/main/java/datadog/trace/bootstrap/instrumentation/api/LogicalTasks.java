package datadog.trace.bootstrap.instrumentation.api;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.environment.ThreadSupport;
import datadog.trace.api.Config;
import datadog.trace.api.GenericClassValue;
import datadog.trace.util.AgentTaskScheduler;
import java.lang.ref.WeakReference;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import javax.annotation.Nullable;

/**
 * CPA engine: samples local traces and forks their tasks. The tracer installs it when {@code
 * dd.profiling.cpa.enabled} is set and ddprof has the hooks; with CPA off, {@link #CONFIGURED} is a
 * constant {@code false}. A hook on a thread that runs no sampled task costs one plain static read
 * while no sampled trace is live, and a read of its thread's slot otherwise ({@link
 * #mayRunSampledTask}); only a thread that may run one looks its context up.
 */
public final class LogicalTasks implements LogicalTaskApi {
  /** Whether CPA is configured on; read once so disabled call sites fold away. */
  public static final boolean CONFIGURED = Config.get().isProfilingCpaEnabled();

  /** Whether a resubmitted runnable runs again as its previous task: opt-in, see {@link #reuse}. */
  public static final boolean REUSE_RESUBMITTED =
      CONFIGURED && Config.get().isProfilingCpaReuseResubmittedTasks();

  /**
   * Whether a non-root span activated off the trace's tasks runs inline under the root: opt-in, see
   * {@code profiling.cpa.inline.detached.activations}.
   */
  public static final boolean INLINE_DETACHED =
      CONFIGURED && Config.get().isProfilingCpaInlineDetachedActivations();

  /**
   * Whether {@code LockSupport} park and unpark are instrumented: opt-in, see {@link #onUnpark}.
   */
  public static final boolean PARK_EDGES = CONFIGURED && Config.get().isProfilingCpaParkEdges();

  /**
   * Task type prefix of a remote call task, one per call to another service, e.g. {@code
   * remote:grpc:UNARY:pkg.Service/Method}. The analyzer reports its waits as remote time.
   */
  public static final String REMOTE_CALL_PREFIX = "remote:";

  /**
   * Task type prefix of a summary task: {@code summary:<members>:<type>} stands for the {@code
   * <members>} children of one task past its child cap, which share one task id: one summary for
   * its remote calls ({@code <type>} starts with {@link #REMOTE_CALL_PREFIX}), one for the others.
   * Its segments are the members' runs and, on a remote summary, the windows in which a member's
   * call was outstanding, see {@link LogicalTask.Summary}.
   */
  public static final String SUMMARY_PREFIX = "summary:";

  /** JVM-wide cap on newly sampled traces per second. */
  static final int MAX_TRACES_PER_SECOND = 10;

  private static final long WINDOW_NANOS = SECONDS.toNanos(1);
  private static final String LAMBDA_MARKER = "$$Lambda";
  private static final String VIRTUAL_THREAD_LAMBDA = "java.lang.VirtualThread$$Lambda";

  private static final ClassValue<String> TASK_TYPES =
      GenericClassValue.of(type -> normalizeTypeName(type.getName()));

  private static final String COROUTINES_PACKAGE = "kotlinx.coroutines.";

  private static final ClassValue<Boolean> INLINE_TYPES =
      GenericClassValue.of(type ->
          (ForkJoinTask.class.isAssignableFrom(type)
                  && type.getName().startsWith("java.util.stream."))
              || type.getName().startsWith(VIRTUAL_THREAD_LAMBDA)
              || isCoroutineDispatchUnit(type.getName()));

  /**
   * What a coroutine dispatcher runs to start or resume a coroutine, or to drain its queue (see
   * {@link #runsInline}). Releases differ in package and in the drain: {@code LimitedDispatcher}
   * itself before 1.8, its {@code Worker} after.
   */
  private static boolean isCoroutineDispatchUnit(String name) {
    return name.startsWith(COROUTINES_PACKAGE)
        && (name.endsWith(".DispatchedContinuation")
            || name.endsWith(".CancellableContinuationImpl")
            || name.endsWith(".LimitedDispatcher")
            || name.endsWith(".LimitedDispatcher$Worker"));
  }

  /**
   * Runnables that deliver a remote call's callbacks on the application's executor: the drain of
   * grpc-java's call executor and the listener deliveries it runs. Forked inside a call, they run
   * as the call ({@link LogicalTask#describe}), not as a task per message.
   */
  private static final ClassValue<Boolean> REMOTE_CALL_RUN_TYPES =
      GenericClassValue.of(type -> {
        String name = type.getName();
        return name.equals("io.grpc.internal.SerializingExecutor")
            || name.equals(
                "io.grpc.internal.ClientCallImpl$ClientStreamListenerImpl$1MessagesAvailable")
            || name.equals("io.grpc.internal.ClientCallImpl$ClientStreamListenerImpl$1MessageRead");
      });

  /**
   * Sampled traces that have not ended: their root has not finished, their TTL has not passed when
   * last swept, and their state is reachable. Updated under {@link #LIVE_TRACES_LOCK}.
   */
  private static final AtomicInteger LIVE_TRACES = new AtomicInteger();

  /** Guards the tracked-trace registry and {@link #LIVE_TRACES}; an atomic is not a monitor. */
  private static final Object LIVE_TRACES_LOCK = new Object();

  /** Pool id of virtual-thread tasks until a mount names the scheduler's carrier pool. */
  static final String VIRTUAL_THREAD_SCHEDULER = "VirtualThreadScheduler";

  // the pool id of every virtual thread: the carrier pool of the default scheduler, JVM-wide
  @Nullable private static volatile String carrierPool;

  /** Bound on tracked sampled traces; while all are live, new traces are not sampled. */
  static final int MAX_TRACKED_TRACES = 1024;

  /** Period of the sweep that ends sampled traces past their TTL or unreachable. */
  static final long SWEEP_PERIOD_MILLIS = 1000;

  private static final AgentTaskScheduler.Task<LogicalTasks> SWEEP =
      engine -> sweep(System.nanoTime());

  // tracked sampled traces in [0, registrySize), allocated by the first one; guarded by the
  // LIVE_TRACES_LOCK monitor
  @Nullable private static LiveTrace[] registry;
  private static int registrySize;

  /** Slots of {@link #SAMPLED_THREADS}, a power of two. */
  static final int SAMPLED_THREAD_SLOTS = 4096;

  /**
   * Per thread-id slot, the scope stacks whose top runs a sampled task (shared slots: non-zero
   * means "maybe"). Written under its monitor, read plainly: a thread sees its own count, which any
   * racing write still includes. {@code null} with CPA off.
   */
  @Nullable
  private static final int[] SAMPLED_THREADS = CONFIGURED ? new int[SAMPLED_THREAD_SLOTS] : null;

  /**
   * Plain copy of {@code LIVE_TRACES > 0} for {@link #mayRunSampledTask}. A thread that got the
   * context of a sampled trace saw the trace start, so it reads {@code true} while that trace
   * lives.
   */
  private static boolean liveHint;

  // per thread, the virtual-thread scheduler submits in progress; null with CPA off
  @Nullable
  private static final ThreadLocal<int[]> SCHEDULER_SUBMITS =
      CONFIGURED ? new ThreadLocal<>() : null;

  // test seam: counts currentTask() lookups while set
  @Nullable private static volatile AtomicInteger currentTaskLookups;

  private static volatile LogicalTasks active;

  final LogicalTaskSink sink;
  private final double sampleRate;
  private final int budget;
  private final int maxBudget;
  private final int extraChunk;
  private final int maxChildren;
  @Nullable private final ExtraBudget extra;
  private final long ttlNanos;
  private final AtomicLong windowStart;
  private final AtomicInteger windowCount = new AtomicInteger();
  private volatile ThreadHooks threadHooks;
  @Nullable private volatile AgentTaskScheduler.Scheduled<LogicalTasks> sweepTask;

  /** Creates an engine whose traces keep their starting budget. */
  public LogicalTasks(LogicalTaskSink sink, double sampleRate, int budget, long ttlNanos) {
    this(sink, sampleRate, budget, ttlNanos, budget, 0, 0);
  }

  /**
   * Creates an engine whose running traces may draw more than {@code budget}, up to {@code
   * maxBudget} events each, in chunks of {@code extraChunk} from a bucket of {@code
   * extraRatePerSecond} events per second shared by the JVM. A rate or chunk of 0, or a maximum not
   * above the budget, keeps the budget fixed.
   */
  public LogicalTasks(
      LogicalTaskSink sink,
      double sampleRate,
      int budget,
      long ttlNanos,
      int maxBudget,
      int extraRatePerSecond,
      int extraChunk) {
    this(
        sink,
        sampleRate,
        budget,
        ttlNanos,
        maxBudget,
        extraRatePerSecond,
        extraChunk,
        LogicalTask.MAX_CHILDREN);
  }

  /**
   * As above, with {@code maxChildren} children of one task recorded one by one; the rest share its
   * summary task; a value below 1 counts as 1.
   */
  public LogicalTasks(
      LogicalTaskSink sink,
      double sampleRate,
      int budget,
      long ttlNanos,
      int maxBudget,
      int extraRatePerSecond,
      int extraChunk,
      int maxChildren) {
    this.sink = sink;
    this.sampleRate = sampleRate;
    this.budget = budget;
    this.maxBudget = maxBudget;
    this.extraChunk = extraChunk;
    this.maxChildren = Math.max(1, maxChildren);
    this.extra =
        extraRatePerSecond > 0 && extraChunk > 0 && maxBudget > budget
            ? new ExtraBudget(extraRatePerSecond, extraChunk, System.nanoTime())
            : null;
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
   * Whether some sampled trace is live (its root has not finished, and no sweep found it past its
   * TTL or unreachable): one volatile read that lets hooks skip unsampled traffic. Work of a trace
   * after its root finished is not recorded.
   */
  public static boolean hasLiveTraces() {
    return CONFIGURED && LIVE_TRACES.get() > 0;
  }

  /**
   * Gate of the hooks that act on the calling thread's task: {@code false} means it runs no task of
   * a live sampled trace, without a context lookup. {@code true} can be spurious (a shared slot, a
   * trace whose root finished or TTL passed); callers still look the task up ({@link
   * #currentTask}).
   */
  public static boolean mayRunSampledTask() {
    return CONFIGURED && liveHint && SAMPLED_THREADS[currentThreadSlot()] != 0;
  }

  /** Returns the {@link #mayRunSampledTask} slot of the calling thread, for a scope stack. */
  public static int currentThreadSlot() {
    return slotOf(Thread.currentThread().getId());
  }

  /**
   * Counts one scope stack running a sampled task in {@code slot}; see {@link #currentThreadSlot}.
   */
  public static void enterSampledThread(int slot) {
    synchronized (SAMPLED_THREADS) {
      SAMPLED_THREADS[slot]++;
    }
  }

  /** Undoes one {@link #enterSampledThread} of {@code slot}. */
  public static void exitSampledThread(int slot) {
    synchronized (SAMPLED_THREADS) {
      SAMPLED_THREADS[slot]--;
    }
  }

  static int sampledThreadsIn(int slot) {
    synchronized (SAMPLED_THREADS) {
      return SAMPLED_THREADS[slot];
    }
  }

  /** Sequential thread ids land in distinct slots until they wrap around the table. */
  static int slotOf(long threadId) {
    return (int) threadId & (SAMPLED_THREAD_SLOTS - 1);
  }

  /**
   * Returns the task the calling thread's current context runs in, or {@code null}: the context
   * lookup that {@link #mayRunSampledTask} guards. A context that {@link #isRootFallback} credits
   * to the root (a stored request context re-attached by a callback) names the task of its trace
   * that the thread runs below it, when there is one: the callback runs in that task.
   */
  @Nullable
  public static LogicalTask currentTask() {
    AtomicInteger lookups = currentTaskLookups;
    if (lookups != null) {
      lookups.incrementAndGet();
    }
    Context context = Context.current();
    LogicalTask task = taskOf(context);
    if (task != null && isRootFallback(context, task)) {
      LogicalTask reattaching = reattachingTask(context, task.trace);
      if (reattaching != null) {
        return reattaching;
      }
    }
    return task;
  }

  /** The task of {@code trace} that the calling thread runs below {@code context}, or null. */
  @Nullable
  private static LogicalTask reattachingTask(Context context, LogicalTraceState trace) {
    LogicalTasks engine = active();
    ThreadHooks hooks = engine != null ? engine.threadHooks : null;
    return hooks != null ? hooks.reattachingTask(context, trace) : null;
  }

  /**
   * Admits a natively timed wait (monitor or {@code Object.wait}) of the calling thread as one
   * event of its trace: true only while it runs sampled task {@code taskId} and the budget has a
   * slot. Runs in a JVMTI callback: allocates nothing, takes no application lock.
   */
  public static boolean admitNativeWait(int taskId) {
    if (taskId <= 0 || !mayRunSampledTask()) {
      return false;
    }
    LogicalTask task = currentTask();
    return task != null && task.id() == taskId && task.trace().tryEmitEvent();
  }

  /** Test seam: counts {@link #currentTask} calls into {@code lookups}; {@code null} stops it. */
  public static void countCurrentTaskLookups(@Nullable AtomicInteger lookups) {
    currentTaskLookups = lookups;
  }

  /**
   * Tracks and counts a new sampled trace. With the registry full of live traces, the entry starts
   * ended and uncounted ({@link LiveTrace#tracked} false): the trace must not be sampled.
   */
  static LiveTrace onTraceStarted(LogicalTraceState trace) {
    synchronized (LIVE_TRACES_LOCK) {
      if (registrySize == MAX_TRACKED_TRACES) {
        sweepLocked(System.nanoTime());
      }
      if (registrySize == MAX_TRACKED_TRACES) {
        return new LiveTrace(trace, false);
      }
      if (registry == null) {
        registry = new LiveTrace[MAX_TRACKED_TRACES];
      }
      LiveTrace entry = new LiveTrace(trace, true);
      registry[registrySize++] = entry;
      updateLiveTraces(1);
      return entry;
    }
  }

  /**
   * Ends the tracked traces whose deadline is at or before {@code nowNanos} or whose state is
   * unreachable, and drops the entries of ended traces.
   */
  static void sweep(long nowNanos) {
    synchronized (LIVE_TRACES_LOCK) {
      sweepLocked(nowNanos);
    }
  }

  /** Swap-removes dropped entries, so the loop revisits index {@code i} after a removal. */
  private static void sweepLocked(long nowNanos) {
    int i = 0;
    while (i < registrySize) {
      LiveTrace entry = registry[i];
      if (!entry.isEnded() && nowNanos < entry.deadlineNanos && entry.get() != null) {
        i++;
        continue;
      }
      entry.end(); // no-op when the root finish ended it first
      registry[i] = registry[--registrySize];
      registry[registrySize] = null;
    }
  }

  /** The volatile write comes last: a thread that reads the count also sees the hint. */
  private static void updateLiveTraces(int delta) {
    synchronized (LIVE_TRACES_LOCK) {
      int live = LIVE_TRACES.get() + delta;
      liveHint = live > 0;
      LIVE_TRACES.set(live);
    }
  }

  static int liveTraces() {
    return LIVE_TRACES.get();
  }

  public static void install(LogicalTasks engine) {
    active = engine;
  }

  /** Stops the sweep of {@code engine} and uninstalls it if it is still the installed one. */
  public static void uninstall(LogicalTasks engine) {
    AgentTaskScheduler.Scheduled<LogicalTasks> sweep = engine.sweepTask;
    if (sweep != null) {
      sweep.cancel();
    }
    if (active == engine) {
      active = null;
    }
  }

  /**
   * Sweeps the sampled traces every {@link #SWEEP_PERIOD_MILLIS} on the agent scheduler until
   * {@link #uninstall}, so a root that never finishes stops counting as live once its TTL passes.
   */
  public void startSweep() {
    sweepTask =
        AgentTaskScheduler.get()
            .scheduleAtFixedRate(
                SWEEP, this, SWEEP_PERIOD_MILLIS, SWEEP_PERIOD_MILLIS, MILLISECONDS);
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
    LogicalTraceState trace =
        new LogicalTraceState(
            sink,
            localRootSpanId,
            nowNanos + ttlNanos,
            budget,
            sink.currentTicks(),
            extra,
            maxBudget,
            extraChunk,
            maxChildren);
    return trace.liveTrace.tracked ? trace : null;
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
    if (!trace.admitsTask()) {
      return null;
    }
    return LogicalTask.pendingChild(forkParent(context, trace), sink.currentTicks());
  }

  /** The recorded task a continuation captured from {@code context} forks from. */
  private LogicalTask forkParent(Context context, LogicalTraceState trace) {
    if (context.get(LogicalTask.CONTEXT_KEY) == null) {
      ThreadHooks hooks = threadHooks;
      LogicalTask reattaching = hooks != null ? hooks.reattachingTask(context, trace) : null;
      if (reattaching != null) {
        return reattaching.recorded();
      }
    }
    return taskIn(context, trace).recorded();
  }

  /**
   * Returns the task {@code context} runs in, or {@code null} if its trace is not sampled or is
   * past its deadline: hooks then treat an expired trace's work as unsampled, and a scope stack
   * stops counting it at its next push, pop or swap.
   */
  @Nullable
  public static LogicalTask taskOf(Context context) {
    LogicalTraceState trace = traceOf(context);
    return trace != null && !trace.isExpired() ? taskIn(context, trace) : null;
  }

  private static LogicalTask taskIn(Context context, LogicalTraceState trace) {
    LogicalTask task = context.get(LogicalTask.CONTEXT_KEY);
    // a new trace started inside a task inherits the key, so check it belongs to this trace
    return task != null && task.trace == trace ? task : trace.rootTask;
  }

  /**
   * Whether the calling thread running {@code segment} in {@code context} credits it to the root by
   * {@link #taskIn}'s fallback: the root task, reached because {@code context} names no task of its
   * trace, on a thread other than the one that started the root span. The root's own thread runs it
   * without a task key by design. Allocation-free, for the thread that opens a segment. A caller
   * that finds a task of the trace below {@code context} runs the activation in that task instead.
   */
  public static boolean isRootFallback(Context context, LogicalTask segment) {
    LogicalTraceState trace = segment.trace;
    if (segment != trace.rootTask || Thread.currentThread().getId() == trace.rootThreadId) {
      return false;
    }
    LogicalTask named = context.get(LogicalTask.CONTEXT_KEY);
    return named == null || named.trace != trace;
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

  /**
   * Forks the task of a remote call that the task of {@code context} issues: a FORK edge from that
   * task, type {@code taskType} (starting with {@link #REMOTE_CALL_PREFIX}). Its readiness is
   * unknown: it waits on the remote service, not in a queue. Its callbacks run in it ({@link
   * #attachRemoteCall}).
   *
   * @return the call task, a member of its parent's summary task past the child cap; {@code null}
   *     when {@code context} is not of a live sampled trace or the trace records no more tasks
   */
  @Nullable
  public static LogicalTask forkRemoteCall(Context context, String taskType) {
    return forkCall(context, taskType, false);
  }

  /** {@code bounded}: a bounded client call, whose FORK edge is held back until it is used. */
  @Nullable
  private static LogicalTask forkCall(Context context, String taskType, boolean bounded) {
    LogicalTasks engine = active();
    LogicalTraceState trace = engine != null ? traceOf(context) : null;
    if (trace == null || trace.isExpired()) {
      return null;
    }
    LogicalTask call = engine.fork(context, trace);
    if (call != null) {
      if (bounded) {
        call.describeBoundedCall(taskType);
      } else {
        call.describeRemoteCall(taskType);
      }
    }
    return call;
  }

  /**
   * {@link #forkRemoteCall(Context, String)} from the calling thread's context with the call's
   * {@code span} added: the span's trace, and the task of the context that issues the call.
   */
  @Nullable
  public static LogicalTask forkRemoteCall(AgentSpan span, String taskType) {
    return forkRemoteCall(Context.current().with(span), taskType);
  }

  /** The {@code callType} of the task type of a bounded client call. */
  public static final String BOUNDED_CALL_TYPE = "bounded";

  /**
   * The task type {@code remote:<component>:bounded:<service>} of a bounded client call: {@code
   * bounded} marks its remote time as an upper bound.
   */
  public static String boundedCallType(CharSequence component, @Nullable String service) {
    return REMOTE_CALL_PREFIX
        + component
        + ':'
        + BOUNDED_CALL_TYPE
        + ':'
        + (service != null ? service : "");
  }

  /**
   * Forks the remote call task of the client call that {@code span} times, from the task that
   * issues it; {@link #closeClientCall} closes it when the span finishes. It records the time the
   * span lasts as remote, which includes the client's own work: an upper bound, not an exact time.
   * Nothing is forked for a span of an unsampled trace (no allocation), for a call a remote call's
   * own callback issues, or for a span that already has a call.
   */
  public static void forkClientCall(AgentSpan span, String type) {
    LogicalTasks engine = active();
    LogicalTraceState trace = engine != null && hasLiveTraces() ? traceOf(span) : null;
    if (trace == null || trace.isExpired() || trace.hasOpenCall(span.getSpanId())) {
      return;
    }
    LogicalTask current = currentTask();
    if (current != null && current.isRemoteCall()) {
      return;
    }
    LogicalTask call = forkCall(Context.current().with(span), type, true);
    if (call != null && call.ownsSegments()) {
      call.markBoundedCall();
      trace.addOpenCall(span.getSpanId(), call);
    }
  }

  /**
   * An exact remote call forked under {@code parent} (a client span whose transport is the exact
   * adapter, e.g. a WebClient over Netty) replaces the bounded call of {@code parent}: the exact
   * call carries the remote time, so the bounded one is dropped and records nothing. Does nothing
   * for a span with no open bounded call.
   */
  public static void supersedeBoundedCall(@Nullable AgentSpan parent) {
    LogicalTraceState trace = parent != null && hasLiveTraces() ? traceOf(parent) : null;
    LogicalTask call = trace != null ? trace.removeOpenCall(parent.getSpanId()) : null;
    if (call != null) {
      call.supersede();
    }
  }

  /**
   * Closes the bounded client call of the span {@code spanId}, which just finished, if it has one.
   * When the calling thread issued the call and stayed in one task segment since, the segment ends
   * where the call began and the call completes the task at the finish: its wait is the call's
   * time. A call finished by another thread (an asynchronous client) only closes.
   */
  public static void closeClientCall(LogicalTraceState trace, long spanId) {
    LogicalTask call = trace.removeOpenCall(spanId);
    if (call == null) {
      return;
    }
    call.emitDeferredFork();
    call.markRemoteClosed();
    LogicalTasks engine = active();
    ThreadHooks hooks = engine != null ? engine.threadHooks : null;
    if (hooks != null) {
      hooks.endCallerWait(call);
    }
    call.emitCallMarker(spanId);
    call.clearIssuer();
  }

  /**
   * A virtual thread is about to unmount with {@code context} on top. If its active span is an open
   * bounded client call that this thread issued, the thread blocks in that call: the call is marked
   * so that the remount completes the issuing task. A call whose span is not active (an
   * asynchronous client's, once the call is issued) is left alone, as the thread blocks elsewhere.
   */
  public static void blockInClientCall(Context context) {
    LogicalTask call = activeOpenCall(context);
    if (call != null && call.issuerThread() == Thread.currentThread() && call.ownsSegments()) {
      call.markBlocked();
    }
  }

  /**
   * A virtual thread was just remounted to run {@code context}. If it had unmounted blocked in the
   * bounded client call whose span is active there ({@link #blockInClientCall}), the call completes
   * the issuing task at the wake, so the unmounted gap is the call's time. A call completes its
   * task once: later remounts, and swaps of the thread's scopes that are no unmount, add no edge.
   */
  public static void wakeClientCall(Context context) {
    LogicalTask call = activeOpenCall(context);
    if (call == null || call.issuerThread() != Thread.currentThread() || !call.takeBlocked()) {
      return;
    }
    LogicalTraceState trace = call.trace();
    LogicalTask task = taskIn(context, trace).recorded();
    if (call.ownsSegments() && call.issuer() == task && call.claimCallerEdge()) {
      call.emitDeferredFork();
      trace.emitEdge(call.id(), task.id(), LogicalTaskSink.COMPLETE);
    }
  }

  /**
   * The open bounded client call of {@code span}, or {@code null}: none, or the trace is not live.
   */
  @Nullable
  public static LogicalTask openClientCall(AgentSpan span) {
    LogicalTraceState trace = hasLiveTraces() ? traceOf(span) : null;
    return trace != null ? trace.openCall(span.getSpanId()) : null;
  }

  /**
   * The calling thread, which issued the bounded client call whose span is active, ends a blocking
   * wait of the call's issuer {@code waiting}: the call completes it, stamped at the wake. Once per
   * call; no edge when the thread is blocked in something else than that call.
   *
   * @return whether the call completed {@code waiting}
   */
  public static boolean completeWaitFromActiveCall(LogicalTask waiting) {
    return hasLiveTraces() && completeWaitFromActiveCall(Context.current(), waiting);
  }

  /**
   * Whether the calling thread issued the bounded client call whose span is active: a blocking wait
   * here is the call's, which completes it ({@link #completeWaitFromActiveCall(LogicalTask)}).
   */
  public static boolean inActiveClientCall() {
    LogicalTask call = hasLiveTraces() ? activeOpenCall(Context.current()) : null;
    return call != null && call.issuerThread() == Thread.currentThread() && call.ownsSegments();
  }

  /** {@link #completeWaitFromActiveCall(LogicalTask)} for the call active in {@code context}. */
  public static boolean completeWaitFromActiveCall(Context context, LogicalTask waiting) {
    LogicalTask call = hasLiveTraces() ? activeOpenCall(context) : null;
    return call != null
        && call.issuerThread() == Thread.currentThread()
        && completeWaitOnCall(call, waiting);
  }

  /**
   * The bounded client call {@code call}, whose response the calling thread just waited for,
   * completes {@code waiting}, the task that was blocked: stamped at the wake, once per call. The
   * call may already be closed: the caller knows it is what the thread waited on.
   *
   * @return whether the call completed {@code waiting}
   */
  public static boolean completeWaitOnCall(LogicalTask call, LogicalTask waiting) {
    if (!call.ownsSegments()
        || call.issuer() == null
        || call.issuer().id() != waiting.id()
        || !call.claimCallerEdge()) {
      return false;
    }
    call.trace().emitEdge(call.id(), waiting.id(), LogicalTaskSink.COMPLETE);
    return true;
  }

  /**
   * The calling thread leaves the run of the remote call {@code call} for a segment of {@code
   * task}. If {@code call} delivered a response and {@code task} forked it, directly or through
   * other tasks, the delivery resumes {@code task}: the call completes it, once, stamped before the
   * segment opens.
   */
  public static void completeFromDelivery(LogicalTask run, LogicalTask task) {
    LogicalTask call = run.remoteCallTask();
    if (call != null
        && call.hasRemoteOutput()
        && !task.isRemoteCall()
        && call.trace() == task.trace()
        && call.isForkedThrough(task)
        && call.claimCallerEdge()) {
      call.trace().emitEdge(call.id(), task.id(), LogicalTaskSink.COMPLETE);
    }
  }

  /** The open bounded client call of the active span of {@code context}, or {@code null}. */
  @Nullable
  private static LogicalTask activeOpenCall(Context context) {
    AgentSpan span = hasLiveTraces() ? AgentSpan.fromContext(context) : null;
    LogicalTraceState trace = span != null ? traceOf(span) : null;
    return trace != null ? trace.openCall(span.getSpanId()) : null;
  }

  /**
   * Attaches {@code span} on the calling thread to run a callback of the remote call {@code call}:
   * the span is the active one, as {@code activateSpan} makes it, and the work runs in the call's
   * task instead of the task the span was created in.
   */
  public static ContextScope attachRemoteCall(AgentSpan span, LogicalTask call) {
    return Context.current().with(span).with(LogicalTask.CONTEXT_KEY, call).attach();
  }

  /**
   * Forks the task of a unit of work that the task of {@code context} launches (a coroutine): a
   * FORK edge from that task, named after {@code type}. It is ready now: it queues on a dispatcher.
   *
   * @return the task, a member of its parent's summary task past the child cap; {@code null} when
   *     {@code context} is not of a live sampled trace or the trace records no more tasks
   */
  @Nullable
  public static LogicalTask forkTask(Context context, Class<?> type) {
    LogicalTasks engine = active();
    LogicalTraceState trace = engine != null ? traceOf(context) : null;
    if (trace == null || trace.isExpired()) {
      return null;
    }
    LogicalTask task = engine.fork(context, trace);
    if (task != null) {
      task.describeAs(taskType(type));
    }
    return task;
  }

  /**
   * Forks the task of one tick of a periodic task that the task of {@code owner} scheduled (a FORK
   * edge from it, named after {@code tick}) and attaches it with the span of {@code owner}. The
   * tick is ready now: the scheduler's thread runs it when its time comes.
   *
   * @return the scope of the tick, to close when it ends; {@code null} when {@code owner} is not of
   *     a live sampled trace, its root finished, or the trace records no more tasks
   */
  @Nullable
  public static ContextScope forkTick(Context owner, Object tick) {
    LogicalTasks engine = active();
    LogicalTraceState trace = engine != null ? traceOf(owner) : null;
    if (trace == null || trace.isExpired() || trace.isEnded()) {
      return null;
    }
    LogicalTask task = engine.fork(owner, trace);
    if (task == null) {
      return null;
    }
    task.describe(TaskWrapper.getUnwrappedType(tick));
    return owner.with(LogicalTask.CONTEXT_KEY, task).attach();
  }

  /**
   * The calling thread resumes {@code awaiter}, a task that was suspended waiting for an event. A
   * COMPLETE edge from the calling task, when it is of the same trace and not the awaiter itself.
   * With {@code queued}, the awaiter's dispatcher will queue it: its readiness is stamped now.
   *
   * @return whether the COMPLETE edge was emitted
   */
  public static boolean resume(LogicalTask awaiter, boolean queued) {
    LogicalTask current = mayRunSampledTask() ? currentTask() : null;
    boolean linked = false;
    if (current != null && current.trace() == awaiter.trace()) {
      int from = current.id();
      int to = awaiter.id();
      if (from == to) {
        // a resume by the coroutine itself: its segment is open, so it neither queues nor waits
        return false;
      }
      if (from != 0 && to != 0) {
        awaiter.trace().emitEdge(from, to, LogicalTaskSink.COMPLETE);
        linked = true;
      }
    }
    if (queued) {
      awaiter.markReady();
    }
    return linked;
  }

  /**
   * The calling thread completes {@code awaiter}, a task that waited for a future: a COMPLETE edge
   * from the calling task when it is of the same trace, else from 0 (completed outside the trace).
   */
  public static void completeFromCompleter(LogicalTask awaiter) {
    LogicalTask current = mayRunSampledTask() ? currentTask() : null;
    int from = current != null && current.trace() == awaiter.trace() ? current.id() : 0;
    completeFrom(awaiter, from);
  }

  /** {@code waiting} woke because something outside its trace completed what it waited for. */
  public static void completeFromOutside(LogicalTask waiting) {
    completeFrom(waiting, 0);
  }

  private static void completeFrom(LogicalTask awaiter, int from) {
    if (awaiter.id() != 0) {
      awaiter.trace().emitEdge(from, awaiter.id(), LogicalTaskSink.COMPLETE);
    }
  }

  /**
   * Starts the dispatch of a coroutine resume whose edge the calling task just emitted ({@link
   * #resume}). Until {@link #endResumeDispatch}, a park this task unparks still splits but gets no
   * wake edge: the thread wakes to run the resumed coroutine, which has the edge already.
   *
   * @return the token to pass to {@link #endResumeDispatch}; {@code null} with park edges off
   */
  @Nullable
  public static Object beginResumeDispatch() {
    LogicalTask current = RESUMERS != null ? currentTask() : null;
    if (current == null) {
      return null;
    }
    LogicalTask[] resumer = RESUMERS.get();
    if (resumer == null) {
      resumer = new LogicalTask[1];
      RESUMERS.set(resumer);
    }
    LogicalTask previous = resumer[0];
    resumer[0] = current.recorded();
    return previous != null ? previous : NO_RESUMER;
  }

  /** Ends the dispatch {@link #beginResumeDispatch} returned the non-null {@code token} for. */
  public static void endResumeDispatch(Object token) {
    LogicalTask[] resumer = RESUMERS != null ? RESUMERS.get() : null;
    if (resumer != null) {
      resumer[0] = token instanceof LogicalTask ? (LogicalTask) token : null; // nesting-safe
    }
  }

  /**
   * The calling thread's task asks the remote call {@code call} for {@code count} more messages
   * (flow control). The request gates the call only when the call had delivered every message asked
   * for before and had delivered one already: a JOIN_AND edge from that task into the call then
   * says the time the call waited for the request is not remote time. A request made while demand
   * was outstanding (asked ahead, or messages still to deliver), the initial request, and requests
   * the call's own deliveries make (automatic flow control) add none.
   */
  public static void onRemoteCallRequest(LogicalTask call, int count) {
    if (count > 0 && call.addRemoteDemand(count) <= 0 && call.hasRemoteOutput()) {
      joinCurrentTaskInto(call);
    }
  }

  /**
   * The calling thread's task has sent request data of the remote call {@code call} (a streaming
   * message, or the end of the request): a JOIN_AND edge from that task into the call, so the time
   * the call waited for its request is not remote time. Unlike {@link #onRemoteCallRequest}, it
   * applies before the call delivered anything. Data sent after the transport closed the call adds
   * none: the call ended without waiting for it.
   */
  public static void onRemoteCallSend(LogicalTask call) {
    if (!call.isRemoteClosed()) {
      joinCurrentTaskInto(call);
    }
  }

  private static void joinCurrentTaskInto(LogicalTask call) {
    LogicalTask current = currentTask();
    if (current != null && current.trace() == call.trace() && current.id() != call.id()) {
      call.trace().emitEdge(current.id(), call.id(), LogicalTaskSink.JOIN_AND);
    }
  }

  /** Names the task carried by {@code continuation} after the object it was captured for. */
  public static void describe(ContextContinuation continuation, Object task) {
    if (CONFIGURED && continuation instanceof LogicalTask.Holder && task != null) {
      LogicalTask logicalTask = ((LogicalTask.Holder) continuation).logicalTask();
      if (logicalTask != null) {
        if (inSchedulerSubmit()) {
          logicalTask.inline();
        } else {
          logicalTask.describe(TaskWrapper.getUnwrappedType(task));
        }
      }
    }
  }

  /**
   * With {@link #REUSE_RESUBMITTED}, makes the pending task of {@code continuation} another run of
   * {@code previous}, the task the same runnable ran last ({@link LogicalTask#reuse}). Call it
   * before the task is named.
   */
  public static void reuse(ContextContinuation continuation, @Nullable LogicalTask previous) {
    if (REUSE_RESUBMITTED && previous != null && continuation instanceof LogicalTask.Holder) {
      LogicalTask task = ((LogicalTask.Holder) continuation).logicalTask();
      if (task != null) {
        task.reuse(previous);
      }
    }
  }

  /**
   * Starts a virtual thread's submit of its continuation or timeout task to its scheduler: until
   * {@link #exitSchedulerSubmit}, tasks the calling thread names run inline. Unlike the type check
   * of {@link #runsInline}, this holds when the task's wrapper was loaded before the agent.
   *
   * @return whether it counted, so the caller must call {@link #exitSchedulerSubmit}
   */
  public static boolean enterSchedulerSubmit() {
    if (!hasLiveTraces()) {
      return false;
    }
    int[] depth = SCHEDULER_SUBMITS.get();
    if (depth == null) {
      depth = new int[1];
      SCHEDULER_SUBMITS.set(depth);
    }
    depth[0]++;
    return true;
  }

  /** Ends a submit that {@link #enterSchedulerSubmit} counted. */
  public static void exitSchedulerSubmit() {
    SCHEDULER_SUBMITS.get()[0]--;
  }

  private static boolean inSchedulerSubmit() {
    int[] depth = SCHEDULER_SUBMITS.get();
    return depth != null && depth[0] > 0;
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
   * Marks the readiness of {@code task} unknown until it is stamped again: after a run of a task
   * that suspends, its next segment waited on inputs, not in a queue.
   */
  public static void deferReady(LogicalTask task) {
    task.deferReady();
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
   * Makes the task carried by {@code continuation} run as {@code inner}, the task of the work it
   * wraps; see {@link LogicalTask#adopt}. Otherwise names it after {@code task}.
   */
  public static void adoptOrDescribe(
      ContextContinuation continuation, @Nullable LogicalTask inner, Object task) {
    adoptOrDescribe(continuation, inner, null, task);
  }

  /**
   * Like {@link #adoptOrDescribe(ContextContinuation, LogicalTask, Object)}; a task that does not
   * adopt {@code inner} first becomes another run of {@code previous} ({@link #reuse}).
   */
  public static void adoptOrDescribe(
      ContextContinuation continuation,
      @Nullable LogicalTask inner,
      @Nullable LogicalTask previous,
      Object task) {
    if (CONFIGURED && continuation instanceof LogicalTask.Holder) {
      LogicalTask own = ((LogicalTask.Holder) continuation).logicalTask();
      if (own != null && inner != null && own.adopt(inner)) {
        return;
      }
      reuse(continuation, previous);
      describe(continuation, task);
    }
  }

  /** {@link #taskContext(ContextContinuation, Object, LogicalTask, Context)} with no inner task. */
  public static Context taskContext(
      ContextContinuation continuation, Object task, Context context) {
    return taskContext(continuation, task, null, context);
  }

  /**
   * Returns {@code context} with the task carried by {@code continuation}, for work that runs the
   * captured context directly instead of resuming the continuation (virtual threads). That task
   * adopts {@code inner}, the task of the work the thread runs, when there is one.
   */
  public static Context taskContext(
      ContextContinuation continuation, Object task, @Nullable LogicalTask inner, Context context) {
    if (CONFIGURED && continuation instanceof LogicalTask.Holder) {
      adoptOrDescribe(continuation, inner, task);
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

  /** Notes the bounded client call the calling virtual thread is about to block in, if any. */
  public static void beforeUnmount() {
    LogicalTasks engine = active();
    ThreadHooks hooks = engine != null ? engine.threadHooks : null;
    if (hooks != null) {
      hooks.beforeUnmount();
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

  private static final int UNPARK_SLOTS = 1024;
  private static final AtomicReferenceArray<Unparker> UNPARKERS =
      new AtomicReferenceArray<>(UNPARK_SLOTS);

  // shorter parks are lock handoffs: a split would cost two events for a wait of no size
  private static final long MIN_PARK_NANOS = MILLISECONDS.toNanos(1);

  // per thread, the task dispatching a coroutine resume it linked; null with park edges off
  @Nullable
  private static final ThreadLocal<LogicalTask[]> RESUMERS =
      PARK_EDGES ? new ThreadLocal<>() : null;

  private static final Object NO_RESUMER = new Object();

  /** {@link #enterWait} token of a wait that uncounted its thread but ended no task segment. */
  public static final Object UNCOUNTED_WAIT = new Object();

  /**
   * Starts a blocking wait on a pending future, right before the calling thread may park: ends its
   * sampled task segment ({@link #beginWait}) and, on a traced platform thread, stops counting it
   * in its root's {@code activeCount}. Virtual threads are skipped: unmount clears their context.
   * An untraced thread that runs no sampled task pays one context lookup.
   *
   * @return the token to pass to {@link #exitWait} on every exit of the wait: the waiting task,
   *     {@link #UNCOUNTED_WAIT}, or {@code null} when nothing was changed
   */
  @Nullable
  public static Object enterWait() {
    LogicalTasks engine = active();
    if (engine == null) {
      return null;
    }
    LogicalTask waiting = mayRunSampledTask() ? beginWait() : null;
    if (waiting == null && AgentSpan.fromContext(Context.current()) == null) {
      return null;
    }
    if (ThreadSupport.isVirtual()) {
      return waiting;
    }
    engine.sink.suspendActiveRoot();
    return waiting != null ? waiting : UNCOUNTED_WAIT;
  }

  /**
   * Ends the wait {@link #enterWait} returned the non-null {@code token} for: counts the thread
   * again if the wait uncounted it. The caller then ends the wait of a task token with its
   * future-specific edges, which reopen the segment ({@link #endWait}).
   */
  public static void exitWait(Object token) {
    LogicalTasks engine = active();
    // a virtual thread stays virtual, so a task token of one was never uncounted
    if (engine != null && (token == UNCOUNTED_WAIT || !ThreadSupport.isVirtual())) {
      engine.sink.resumeActiveRoot();
    }
  }

  /**
   * Remembers the calling task as the one that unparks {@code target}, so the task that wakes from
   * its park gets an edge from it ({@link #exitPark}, {@link #onWake}). A target that is not
   * waiting has no park to end, so it is not recorded: its permit is not what a later park waits
   * for. The caller gates on {@link #mayRunSampledTask}, so unsampled traffic pays nothing here.
   */
  public static void onUnpark(@Nullable Thread target) {
    if (target == null) {
      return;
    }
    Thread.State state = target.getState();
    if (state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING) {
      return;
    }
    LogicalTask unparker = currentTask();
    if (unparker != null) {
      long threadId = target.getId();
      UNPARKERS.set(
          unparkSlot(threadId), new Unparker(unparker, threadId, !dispatchesResume(unparker)));
    }
  }

  /** Whether {@code unparker} is in a {@link #beginResumeDispatch} on the calling thread. */
  private static boolean dispatchesResume(LogicalTask unparker) {
    LogicalTask[] resumer = RESUMERS != null ? RESUMERS.get() : null;
    return resumer != null && resumer[0] != null && resumer[0] == unparker.recorded();
  }

  /**
   * Starts a park of the calling platform thread, which runs a sampled task: the token to pass to
   * {@link #exitPark}, or {@code null} when the thread has no open segment (another wait hook ended
   * it) or is virtual (its unmount ends the segment, its mount calls {@link #onWake}). The segment
   * stays open: a park nothing sampled ends, such as a timeout, changes nothing.
   */
  @Nullable
  public static Object enterPark() {
    LogicalTasks engine = active();
    ThreadHooks hooks = engine != null ? engine.threadHooks : null;
    if (hooks == null || ThreadSupport.isVirtual()) {
      return null;
    }
    LogicalTask segment = hooks.openSegmentTask();
    if (segment == null) {
      return null;
    }
    dropUnparker(); // a task that unparked this thread before the park woke nothing
    return new Park(segment, engine.sink.currentTicks(), System.nanoTime());
  }

  /**
   * Ends the park {@link #enterPark} returned {@code token} for. When a task of the same trace
   * unparked the thread and the park lasted at least {@link #MIN_PARK_NANOS}, the segment is split
   * around the park and the unparker gets a COMPLETE edge into the waiting task, stamped at wake.
   * Any other end of the park (timeout, interrupt, an unparker outside the trace) adds nothing.
   */
  public static void exitPark(Object token) {
    if (!(token instanceof Park)) {
      return;
    }
    Park park = (Park) token;
    Unparker unparker = takeUnparker(Thread.currentThread().getId());
    LogicalTask task = unparker != null ? unparker.get() : null;
    LogicalTasks engine = active();
    ThreadHooks hooks = engine != null ? engine.threadHooks : null;
    if (task != null
        && hooks != null
        && System.nanoTime() - park.startNanos >= MIN_PARK_NANOS
        && joinsWake(task, park.waiting)) {
      hooks.splitOpenSegment(park.waiting, park.startTicks, unparker.linksWake ? task : null);
    }
  }

  /**
   * The calling virtual thread mounted again to run {@code resumed}: its unparker, if a task of the
   * same trace unparked it while it was unmounted, gets a COMPLETE edge into it, stamped before the
   * segment reopens.
   */
  public static void onWake(LogicalTask resumed) {
    Unparker unparker = takeUnparker(Thread.currentThread().getId());
    LogicalTask task = unparker != null && unparker.linksWake ? unparker.get() : null;
    if (task != null) {
      emitWakeEdge(task, resumed);
    }
  }

  /** Forgets the task that unparked the calling thread: a new park or unmount starts clean. */
  public static void dropUnparker() {
    takeUnparker(Thread.currentThread().getId());
  }

  /** Emits the COMPLETE edge from {@code unparker} into {@code waiting} when they can be linked. */
  public static void emitWakeEdge(LogicalTask unparker, LogicalTask waiting) {
    if (joinsWake(unparker, waiting)) {
      waiting.trace().emitEdge(unparker.id(), waiting.id(), LogicalTaskSink.COMPLETE);
    }
  }

  private static boolean joinsWake(LogicalTask unparker, LogicalTask waiting) {
    int from = unparker.id();
    return unparker.trace() == waiting.trace() && from > 0 && from != waiting.id();
  }

  @Nullable
  private static Unparker takeUnparker(long threadId) {
    int slot = unparkSlot(threadId);
    Unparker unparker = UNPARKERS.get(slot);
    if (unparker == null
        || unparker.threadId != threadId
        || !UNPARKERS.compareAndSet(slot, unparker, null)) {
      return null;
    }
    return unparker;
  }

  private static int unparkSlot(long threadId) {
    return (int) (threadId ^ (threadId >>> 10)) & (UNPARK_SLOTS - 1);
  }

  /** {@link #enterPark} token. */
  private static final class Park {
    final LogicalTask waiting;
    final long startTicks;
    final long startNanos;

    Park(LogicalTask waiting, long startTicks, long startNanos) {
      this.waiting = waiting;
      this.startTicks = startTicks;
      this.startNanos = startNanos;
    }
  }

  /**
   * The task that last unparked a thread, kept in a slot of that thread's id. A slot shared by two
   * threads keeps the later unparker, and a reader checks the id, so a collision loses an edge and
   * never names the wrong task. Weak, so a finished trace is not held.
   */
  private static final class Unparker extends WeakReference<LogicalTask> {
    final long threadId;
    // false for an unpark that dispatches a linked coroutine resume: the wake gets no edge
    final boolean linksWake;

    Unparker(LogicalTask task, long threadId, boolean linksWake) {
      super(task);
      this.threadId = threadId;
      this.linksWake = linksWake;
    }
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

  /**
   * Registry entry of a sampled trace. Weak, so a sweep ends a trace whose state became
   * unreachable. Root finish and sweep race on {@link #end}; only its single winner uncounts the
   * trace.
   */
  static final class LiveTrace extends WeakReference<LogicalTraceState> {
    private static final AtomicIntegerFieldUpdater<LiveTrace> ENDED =
        AtomicIntegerFieldUpdater.newUpdater(LiveTrace.class, "ended");

    /** Whether the trace is in the registry and counted; an untracked one starts ended. */
    final boolean tracked;

    final long deadlineNanos;
    private volatile int ended;

    LiveTrace(LogicalTraceState trace, boolean tracked) {
      super(trace);
      this.tracked = tracked;
      this.deadlineNanos = trace.deadlineNanos;
      this.ended = tracked ? 0 : 1;
    }

    boolean isEnded() {
      return ended != 0;
    }

    /** Ends the trace once; returns whether this call ended and uncounted it. */
    boolean end() {
      if (!ENDED.compareAndSet(this, 0, 1)) {
        return false;
      }
      updateLiveTraces(-1);
      return true;
    }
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
     * The calling virtual thread is about to unmount, before its scopes are swapped out: notes the
     * bounded client call it blocks in.
     */
    default void beforeUnmount() {}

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

    /** Returns the task whose segment is open on the calling thread, or {@code null}. */
    @Nullable
    default LogicalTask openSegmentTask() {
      return null;
    }

    /**
     * Splits the open segment of {@code waiting}, which the calling thread parked in from {@code
     * parkTicks}: it ends there, the COMPLETE edge from {@code unparker} (if not {@code null})
     * follows, and the segment restarts after it. Does nothing when {@code waiting}'s segment is no
     * longer the open one.
     */
    default void splitOpenSegment(
        LogicalTask waiting, long parkTicks, @Nullable LogicalTask unparker) {}

    /**
     * Ends the wait of the task that issued the bounded client call {@code call}, if the calling
     * thread issued it and has run only that task since: the task's segment is split around the
     * call and the call completes it.
     *
     * @return whether the wait was ended
     */
    default boolean endCallerWait(LogicalTask call) {
      return false;
    }

    /**
     * Returns the task of {@code trace} that the calling thread runs below {@code context}, its top
     * activation naming no task (a stored request context re-attached by a callback), or {@code
     * null}: work forked there is that task's, not the root's.
     */
    @Nullable
    default LogicalTask reattachingTask(Context context, LogicalTraceState trace) {
      return null;
    }
  }

  /** Returns the stable, address-free type name recorded as {@code taskType}. */
  public static String taskType(Class<?> type) {
    return TASK_TYPES.get(type);
  }

  /** Deliveries of a remote call run as the call; see {@link #REMOTE_CALL_RUN_TYPES}. */
  static boolean runsInRemoteCall(Class<?> type) {
    return REMOTE_CALL_RUN_TYPES.get(type);
  }

  /**
   * Stream subtasks are one logical step: they run under the task that started the stream. So are
   * the virtual-thread scheduler's own continuations (mount, unpark) and a coroutine dispatcher's
   * units: the virtual thread's or coroutine's own task records the work they run.
   */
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
   * Names the virtual-thread pool after the carrier pool of the first mount seen, e.g. {@code
   * ForkJoinPool-1-worker-}: all virtual threads share the default scheduler's carriers.
   */
  public static void onCarrier(@Nullable Thread carrier) {
    if (carrierPool == null && carrier != null) {
      carrierPool = threadNameFamily(carrier);
    }
  }

  /**
   * Thread name without its trailing index, e.g. {@code cpu-intensive-3} to {@code cpu-intensive-};
   * for a virtual thread, the pool of its carriers ({@link #onCarrier}).
   */
  public static String poolIdOf(Thread thread) {
    if (ThreadSupport.isVirtual(thread)) {
      String pool = carrierPool;
      return pool != null ? pool : VIRTUAL_THREAD_SCHEDULER;
    }
    return threadNameFamily(thread);
  }

  private static String threadNameFamily(Thread thread) {
    String name = thread.getName();
    int end = name.length();
    while (end > 0 && Character.isDigit(name.charAt(end - 1))) {
      end--;
    }
    return end == name.length() ? name : name.substring(0, end);
  }

  @Override
  public int currentTaskId() {
    LogicalTask task = currentTask();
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
