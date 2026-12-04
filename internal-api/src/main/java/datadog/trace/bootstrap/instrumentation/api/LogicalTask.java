package datadog.trace.bootstrap.instrumentation.api;

import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import javax.annotation.Nullable;

/**
 * A CPA task: the root span's task, or work forked from a task. A forked task stays pending until
 * named ({@link #describe}) or first run ({@link #resolve}); then it gets an id and a FORK edge, or
 * goes inline (stream subtask, spent trace) and runs under its parent's id. Past {@link
 * #MAX_CHILDREN} the children of a parent share one summary task instead ({@link Summary}). A
 * pending task can instead adopt the task it wraps ({@link #adopt}) and run as that task.
 */
public final class LogicalTask {
  /** Context key holding the task that the context's work belongs to. */
  public static final ContextKey<LogicalTask> CONTEXT_KEY = ContextKey.named("dd-logical-task");

  /** Recorded children per task; later children share one summary task so fan-out stays bounded. */
  static final int MAX_CHILDREN = 256;

  private static final int PENDING = 0;
  private static final int INLINE = -1;
  private static final int ADOPTED = -2;

  /** {@link #readyTicks} of a task that waits on inputs; a real tick count, 0 included, is not. */
  private static final long READY_UNKNOWN = Long.MIN_VALUE;

  // request(Integer.MAX_VALUE) switches flow control off: the call is never held for a request
  private static final int UNBOUNDED_DEMAND = Integer.MAX_VALUE;

  private static final AtomicIntegerFieldUpdater<LogicalTask> REMOTE_DEMAND =
      AtomicIntegerFieldUpdater.newUpdater(LogicalTask.class, "remoteDemand");
  private static final AtomicIntegerFieldUpdater<LogicalTask> CHILDREN =
      AtomicIntegerFieldUpdater.newUpdater(LogicalTask.class, "children");
  private static final AtomicIntegerFieldUpdater<LogicalTask> CALLER_EDGE =
      AtomicIntegerFieldUpdater.newUpdater(LogicalTask.class, "callerEdge");
  private static final AtomicIntegerFieldUpdater<LogicalTask> BLOCKED =
      AtomicIntegerFieldUpdater.newUpdater(LogicalTask.class, "blocked");
  private static final AtomicIntegerFieldUpdater<LogicalTask> FORK_PENDING =
      AtomicIntegerFieldUpdater.newUpdater(LogicalTask.class, "forkPending");

  final LogicalTraceState trace;

  /** The recorded task this one was forked from; {@code null} only for the root task. */
  @Nullable final LogicalTask parent;

  private volatile long readyTicks;
  private volatile int id;
  private volatile int children;
  private volatile String taskType;
  private volatile String poolId;
  // written before id becomes ADOPTED, so a reader that saw ADOPTED sees it
  @Nullable private volatile LogicalTask adopted;
  // on a parent: the task that stands for its children past MAX_CHILDREN, created by the first one
  @Nullable private volatile LogicalTask summaryTask;
  // on a summary task: what its members ran; on a member, the summary it reports to
  @Nullable private volatile Summary summary;
  @Nullable private volatile LogicalTask summarizedBy;
  // a remote call delivered a response message: a later request from its consumer gates the call
  private volatile boolean remoteOutput;
  private volatile boolean remoteClosed;
  // messages the consumer requested and the call has not delivered; UNBOUNDED_DEMAND never drains
  private volatile int remoteDemand;
  // the call task this remote-call task or run belongs to: itself for the call, null otherwise
  @Nullable private volatile LogicalTask remoteCall;
  // the thread that issued a bounded client call; cleared once the call is closed
  @Nullable private volatile Thread issuerThread;
  // 1 once the call completed its issuer; a bounded call completes it at most once
  private volatile int callerEdge;
  // 1 while the issuer's virtual thread is unmounted from inside the call, until it remounts
  private volatile int blocked;
  // 1 while a bounded call's FORK edge is not emitted yet: see describeBoundedCall
  private volatile int forkPending;

  /** The tick this task was created at: for a pending child, the tick of its fork. */
  private final long forkTicks;

  private LogicalTask(LogicalTraceState trace, LogicalTask parent, long readyTicks, int id) {
    this.trace = trace;
    this.parent = parent;
    this.readyTicks = readyTicks;
    this.forkTicks = readyTicks;
    this.id = id;
  }

  static LogicalTask root(LogicalTraceState trace) {
    return new LogicalTask(trace, null, trace.rootStartTicks, LogicalTraceState.ROOT_TASK_ID);
  }

  /** Returns an inline task under {@code recorded}: it runs in the open segment with its id. */
  static LogicalTask inlineUnder(LogicalTask recorded) {
    return new LogicalTask(recorded.trace, recorded, 0, INLINE);
  }

  /** Creates a pending child; {@code parent} must be a recorded (non-inline) task. */
  static LogicalTask pendingChild(LogicalTask parent, long readyTicks) {
    return new LogicalTask(parent.trace, parent, readyTicks, PENDING);
  }

  public LogicalTraceState trace() {
    return trace;
  }

  /** Returns the id that samples carry while this task runs; 0 while still pending. */
  public int id() {
    int current = id;
    if (current == INLINE) {
      return parent.id;
    }
    return current == ADOPTED ? adopted.id() : current;
  }

  /** Returns the recorded task whose id {@link #id()} reports. */
  public LogicalTask recorded() {
    int current = id;
    if (current == INLINE) {
      return parent;
    }
    return current == ADOPTED ? adopted.recorded() : this;
  }

  /** Returns the task that runs this task's work: the one it adopted, or itself. */
  public LogicalTask target() {
    return id == ADOPTED ? adopted : this;
  }

  /** Whether this task's activations are emitted as its own segments: recorded, root included. */
  public boolean ownsSegments() {
    return id >= LogicalTraceState.ROOT_TASK_ID;
  }

  /**
   * Whether this is a recorded remote call task ({@link LogicalTasks#REMOTE_CALL_PREFIX}) or a run
   * of one: runs share the call's id and type.
   */
  public boolean isRemoteCall() {
    String type = taskType;
    return ownsSegments() && type != null && type.startsWith(LogicalTasks.REMOTE_CALL_PREFIX);
  }

  /** Records that this remote call delivered a response message. */
  public void markRemoteOutput() {
    if (!remoteOutput) {
      remoteOutput = true;
    }
  }

  /** Records that the transport closed this remote call: it takes no more request data. */
  public void markRemoteClosed() {
    remoteClosed = true;
  }

  /** Whether the transport closed this remote call ({@link #markRemoteClosed}). */
  public boolean isRemoteClosed() {
    return remoteClosed;
  }

  /**
   * Adds {@code count} requested messages to the demand of this remote call.
   *
   * @return the demand before: 0 means the call had delivered everything asked for, so it waited
   *     for this request
   */
  int addRemoteDemand(int count) {
    for (; ; ) {
      int before = remoteDemand;
      long sum = (long) before + count;
      int after = sum >= UNBOUNDED_DEMAND ? UNBOUNDED_DEMAND : (int) sum;
      if (REMOTE_DEMAND.compareAndSet(this, before, after)) {
        return before;
      }
    }
  }

  /**
   * Records that the remote call this task or run belongs to delivered one response message to its
   * consumer, which uses up one requested message. No effect on a task of no remote call.
   */
  public void onRemoteMessageDelivered() {
    LogicalTask call = recorded().remoteCall;
    if (call == null) {
      return;
    }
    for (; ; ) {
      int before = call.remoteDemand;
      if (before <= 0
          || before == UNBOUNDED_DEMAND
          || REMOTE_DEMAND.compareAndSet(call, before, before - 1)) {
        return;
      }
    }
  }

  /**
   * Marks this remote call as a bounded client call issued by the calling thread: its time is an
   * upper bound of the remote time, as the call's span also covers the client's own work.
   */
  void markBoundedCall() {
    issuerThread = Thread.currentThread();
  }

  /** The thread that issued this bounded client call, or {@code null} once it was closed. */
  @Nullable
  public Thread issuerThread() {
    return issuerThread;
  }

  void clearIssuer() {
    issuerThread = null;
  }

  /** Claims the call's one completion of its issuer; {@code false} if it was already claimed. */
  public boolean claimCallerEdge() {
    return CALLER_EDGE.compareAndSet(this, 0, 1);
  }

  /** The issuing virtual thread unmounted while this call was the active span: it blocked in it. */
  void markBlocked() {
    blocked = 1;
  }

  /**
   * Returns whether the issuing thread was blocked in this call since the last take, and ends it.
   */
  boolean takeBlocked() {
    return BLOCKED.compareAndSet(this, 1, 0);
  }

  /** The tick this task was forked at. */
  public long forkTicks() {
    return forkTicks;
  }

  /** The recorded task that issued this call, or {@code null} for the root task. */
  @Nullable
  public LogicalTask issuer() {
    return parent;
  }

  /**
   * Emits the one-tick segment that records a bounded call task: only segments carry a task's type
   * to the analyzer, and a synchronous client call runs no callback of its own.
   */
  void emitCallMarker(long spanId) {
    long ticks = trace.sink.currentTicks();
    emitSegment(spanId, ticks, ticks + 1);
  }

  /** Whether this remote call delivered a response message ({@link #markRemoteOutput}). */
  public boolean hasRemoteOutput() {
    return remoteOutput;
  }

  /** Whether this task runs under its parent's id and has no segments of its own. */
  public boolean isInline() {
    return id == INLINE;
  }

  /** Returns an inline task under this task's parent, for activations that run none of its work. */
  public LogicalTask dispatchView() {
    return new LogicalTask(trace, parent, 0, INLINE);
  }

  long readyTicks() {
    return readyTicks;
  }

  /** Whether the ready time is known; unknown for a task that waited on inputs, not in a queue. */
  public boolean readyKnown() {
    return readyTicks != READY_UNKNOWN;
  }

  /** Marks the readiness as unknown: the task waits on inputs, not in a queue. */
  void deferReady() {
    readyTicks = READY_UNKNOWN;
  }

  /** Stamps the readiness now, when the task is handed to its executor. */
  void markReady() {
    readyTicks = trace.sink.currentTicks();
  }

  String taskType() {
    return taskType;
  }

  String poolId() {
    return poolId;
  }

  /**
   * Names the task from the forked object's class and records it, inlines stream subtasks, or makes
   * a delivery forked inside a remote call another run of the call.
   */
  void describe(@Nullable Class<?> type) {
    if (id != PENDING || type == null) {
      return;
    }
    synchronized (this) {
      if (id == PENDING) {
        if (LogicalTasks.runsInline(type)) {
          id = INLINE;
        } else if (parent.isRemoteCall() && LogicalTasks.runsInRemoteCall(type)) {
          // a delivery of the call: another run of it, no FORK; it keeps its ready time and pool
          taskType = parent.taskType;
          id = parent.id;
          remoteCall = parent.remoteCall;
        } else {
          taskType = LogicalTasks.taskType(type);
          mint();
        }
      }
    }
  }

  /**
   * Makes a still-pending task run as {@code inner}, a task of the same trace whose work it wraps
   * (an executor's runner or a virtual thread created for an already forked task): it gets no FORK
   * edge and reports the adopted task's id, but has no segments, so the adopted task's segments
   * still start and end with its own activations.
   *
   * @return whether this task now runs as {@code inner}
   */
  public boolean adopt(LogicalTask inner) {
    LogicalTask target = inner.target();
    if (id != PENDING || target == this || target.trace != trace) {
      return false;
    }
    synchronized (this) {
      if (id != PENDING) {
        return false;
      }
      adopted = target;
      id = ADOPTED;
      return true;
    }
  }

  /** Names a pending task {@code type} and records it, whatever object it stands for. */
  void describeAs(String type) {
    if (id != PENDING) {
      return;
    }
    synchronized (this) {
      if (id == PENDING) {
        taskType = type;
        mint();
      }
    }
  }

  /**
   * Names a pending task as the remote call {@code type} and records it. Its readiness is unknown:
   * the call waits on the remote service, not in a queue.
   */
  void describeRemoteCall(String type) {
    if (id != PENDING) {
      return;
    }
    synchronized (this) {
      if (id == PENDING) {
        taskType = type;
        readyTicks = READY_UNKNOWN;
        remoteCall = this;
        mint();
      }
    }
  }

  /**
   * Names a pending task as the bounded client call {@code type}, like {@link #describeRemoteCall}
   * but without its FORK edge: {@link #emitDeferredFork} sends it when the call is closed, woken or
   * records a segment, so a call that {@link #supersede} replaces leaves no trace in the events.
   */
  void describeBoundedCall(String type) {
    if (id != PENDING) {
      return;
    }
    synchronized (this) {
      if (id == PENDING) {
        taskType = type;
        readyTicks = READY_UNKNOWN;
        remoteCall = this;
        mint(true);
      }
    }
  }

  /** Sends the FORK edge that {@link #describeBoundedCall} held back, once. */
  void emitDeferredFork() {
    if (forkPending == 1 && FORK_PENDING.compareAndSet(this, 1, 0)) {
      trace.emitEdge(parent.id, id, LogicalTaskSink.FORK);
    }
  }

  /**
   * Drops this bounded call for an exact one that replaces it: the held-back FORK edge is never
   * sent, so the call emits nothing, and no later hook completes or marks it.
   */
  void supersede() {
    FORK_PENDING.set(this, 0);
    remoteClosed = true;
    issuerThread = null;
  }

  /** Makes a still-pending task run under its parent without being recorded. */
  void inline() {
    if (id != PENDING) {
      return;
    }
    synchronized (this) {
      if (id == PENDING) {
        id = INLINE;
      }
    }
  }

  /**
   * Makes this pending task another run of {@code previous}, the task its runnable ran before: it
   * takes previous's id, type and pool, and emits no FORK. Its segments keep their own ready time.
   * Only for a recorded {@code previous} of this trace that this task's parent forked, or that is
   * the parent (a runnable that resubmits itself); otherwise nothing changes.
   */
  void reuse(LogicalTask previous) {
    if (id != PENDING
        || previous.trace != trace
        || !previous.ownsSegments()
        || previous.parent == null
        || (previous.parent != parent && previous != parent)) {
      return;
    }
    synchronized (this) {
      if (id == PENDING) {
        taskType = previous.taskType;
        poolId = previous.poolId;
        id = previous.id;
      }
    }
  }

  /** Records a task that no call site described, naming it {@code fallbackType}. */
  public void resolve(String fallbackType) {
    if (id != PENDING) {
      return;
    }
    synchronized (this) {
      if (id == PENDING) {
        if (taskType == null) {
          taskType = fallbackType;
        }
        mint();
      }
    }
  }

  /** Caller holds the monitor and saw {@code PENDING}. */
  private void mint() {
    mint(false);
  }

  /**
   * As {@link #mint()}; with {@code deferFork} the FORK edge waits for {@link #emitDeferredFork}.
   */
  private void mint(boolean deferFork) {
    if (!trace.admitsTask()) {
      id = INLINE;
    } else if (parent.reserveChild()) {
      int childId = trace.mintTaskId();
      if (deferFork) {
        forkPending = 1;
      }
      id = childId;
      if (!deferFork) {
        trace.emitEdge(parent.id, childId, LogicalTaskSink.FORK);
      }
    } else {
      joinSummary();
    }
  }

  private boolean reserveChild() {
    return CHILDREN.incrementAndGet(this) <= MAX_CHILDREN;
  }

  /**
   * Makes this task a member of its parent's summary task: it reports that task's id and its
   * segments only add to the summary's totals, so a fan-out past the cap costs one FORK edge and
   * one flush however many tasks it holds. Caller holds the monitor and saw {@code PENDING}.
   */
  private void joinSummary() {
    LogicalTask summaryOfParent = parent.summaryTask(taskType);
    if (summaryOfParent == null) {
      id = INLINE;
      return;
    }
    summaryOfParent.summary.addMember();
    summarizedBy = summaryOfParent;
    id = summaryOfParent.id;
  }

  /** Returns the summary task of this parent's children past the cap, creating it on first use. */
  @Nullable
  private LogicalTask summaryTask(@Nullable String memberType) {
    LogicalTask existing = summaryTask;
    if (existing != null) {
      return existing;
    }
    synchronized (this) {
      if (summaryTask == null && trace.admitsTask()) {
        LogicalTask created = new LogicalTask(trace, this, trace.sink.currentTicks(), id);
        created.id = trace.mintTaskId();
        created.taskType = memberType;
        created.summary = new Summary(created.readyTicks);
        trace.emitEdge(id, created.id, LogicalTaskSink.FORK);
        trace.addSummary(created);
        summaryTask = created;
      }
      return summaryTask;
    }
  }

  /** Sets the pool the task first ran on; later activations keep it. */
  public void claimPool(String pool) {
    if (poolId == null) {
      poolId = pool;
    }
  }

  /**
   * Emits one active segment {@code [startTicks, endTicks]} when the trace budget allows it; an
   * unknown readiness is sent as 0 without {@link LogicalTaskSink#READY_KNOWN}.
   */
  public void emitSegment(long spanId, long startTicks, long endTicks) {
    emitSegment(spanId, startTicks, endTicks, false);
  }

  /**
   * Emits one active segment like {@link #emitSegment(long, long, long)}; {@code rootFallback} adds
   * {@link LogicalTaskSink#ROOT_FALLBACK}, see {@link LogicalTasks#isRootFallback}.
   */
  public void emitSegment(long spanId, long startTicks, long endTicks, boolean rootFallback) {
    if (!ownsSegments()) {
      return;
    }
    emitDeferredFork();
    LogicalTask summarizing = summarizedBy;
    if (summarizing != null) {
      summarizing.summary.addRun(poolId, startTicks, endTicks);
      return;
    }
    if (!trace.tryEmit()) {
      return;
    }
    String type = taskType;
    String pool = poolId;
    long ready = readyTicks;
    boolean known = ready != READY_UNKNOWN;
    trace.sink.recordLogicalTask(
        trace.localRootSpanId,
        spanId,
        id,
        type != null ? type : "",
        pool != null ? pool : "",
        known ? ready : 0,
        startTicks,
        endTicks,
        (byte)
            ((known ? LogicalTaskSink.READY_KNOWN : 0)
                | (rootFallback ? LogicalTaskSink.ROOT_FALLBACK : 0)));
  }

  /**
   * Emits the totals of this summary task, once the trace ends: one segment over its first start to
   * its last end when its runs cover that span, else a segment of their total time from the first
   * start and an empty one at the last end. The type becomes {@link LogicalTasks#SUMMARY_PREFIX} +
   * member count + {@code ':'} + the first member's type. Bypasses the budget like the root anchor:
   * there is at most one per parent that went past the cap.
   */
  void flushSummary(long spanId) {
    Summary totals = summary;
    if (totals == null) {
      return;
    }
    totals.flush(this, spanId);
  }

  /** The runs of the tasks past a parent's child cap, summed. */
  static final class Summary {
    private final long readyTicks;
    private int members;
    private long runs;
    private long totalTicks;
    private long firstStart = Long.MAX_VALUE;
    private long lastEnd = Long.MIN_VALUE;
    @Nullable private String pool;

    Summary(long readyTicks) {
      this.readyTicks = readyTicks;
    }

    synchronized void addMember() {
      members++;
    }

    synchronized void addRun(@Nullable String runPool, long startTicks, long endTicks) {
      runs++;
      totalTicks += Math.max(0, endTicks - startTicks);
      firstStart = Math.min(firstStart, startTicks);
      lastEnd = Math.max(lastEnd, endTicks);
      if (pool == null) {
        pool = runPool;
      }
    }

    synchronized void flush(LogicalTask task, long spanId) {
      String memberType = task.taskType != null ? task.taskType : "";
      String type = LogicalTasks.SUMMARY_PREFIX + members + ':' + memberType;
      String poolId = pool != null ? pool : "";
      LogicalTaskSink sink = task.trace.sink;
      long rootId = task.trace.localRootSpanId;
      if (runs == 0) {
        sink.recordLogicalTask(
            rootId,
            spanId,
            task.id,
            type,
            poolId,
            readyTicks,
            readyTicks,
            readyTicks,
            LogicalTaskSink.READY_KNOWN);
      } else if (totalTicks >= lastEnd - firstStart) {
        sink.recordLogicalTask(
            rootId,
            spanId,
            task.id,
            type,
            poolId,
            readyTicks,
            firstStart,
            lastEnd,
            LogicalTaskSink.READY_KNOWN);
      } else {
        sink.recordLogicalTask(
            rootId,
            spanId,
            task.id,
            type,
            poolId,
            readyTicks,
            firstStart,
            firstStart + totalTicks,
            LogicalTaskSink.READY_KNOWN);
        sink.recordLogicalTask(
            rootId,
            spanId,
            task.id,
            type,
            poolId,
            readyTicks,
            lastEnd,
            lastEnd,
            LogicalTaskSink.READY_KNOWN);
      }
    }
  }

  /** Implemented by continuations that carry the task they will run. */
  public interface Holder {
    /** Returns the carried task, or {@code null}. */
    LogicalTask logicalTask();

    /** Returns the captured context with the carried task added, recording the task if needed. */
    Context taskContext();

    /**
     * Resumes the captured context for a call that only hands the task to its executor: the task is
     * inline there, so the calling thread's open segment continues and the task gets none.
     */
    ContextScope resumeForDispatch();
  }

  @Override
  public String toString() {
    return "LogicalTask{" + trace.localRootSpanId + "/" + id + " " + taskType + "}";
  }
}
