package datadog.trace.bootstrap.instrumentation.api;

import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.api.config.ProfilingConfig;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import javax.annotation.Nullable;

/**
 * A CPA task: the root span's task, or work forked from a task. A forked task stays pending until
 * named ({@link #describe}) or first run ({@link #resolve}); then it gets an id and a FORK edge, or
 * goes inline (stream subtask, spent trace) and runs under its parent's id. Past {@link
 * #MAX_CHILDREN} the children of a parent share summary tasks instead ({@link Summary}): one for
 * its remote calls, one for the rest. A pending task can instead adopt the task it wraps ({@link
 * #adopt}) and run as that task.
 */
public final class LogicalTask {
  /** Context key holding the task that the context's work belongs to. */
  public static final ContextKey<LogicalTask> CONTEXT_KEY = ContextKey.named("dd-logical-task");

  /**
   * Default of recorded children per task; later children share one summary task so fan-out stays
   * bounded. The tracer's {@code profiling.cpa.child.cap} sets the cap in use, {@link
   * LogicalTraceState#maxChildren}.
   */
  static final int MAX_CHILDREN = ProfilingConfig.PROFILING_CPA_CHILD_CAP_DEFAULT;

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
  // on a parent: the tasks that stand for its children past MAX_CHILDREN (remote calls, others),
  // each created by its first member
  @Nullable private volatile LogicalTask summaryTask;
  @Nullable private volatile LogicalTask remoteSummaryTask;
  // on a summary task: what its members ran; on a member, the summary it reports to
  @Nullable private volatile Summary summary;
  @Nullable private volatile LogicalTask summarizedBy;
  // on a member of a remote summary, guarded by the summary lock: its outstanding window was
  // taken, and its closing was counted
  private volatile boolean windowTaken;
  private volatile boolean closeCounted;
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
    LogicalTask summarizing = summarizedBy;
    if (summarizing != null && remoteCall == this) {
      summarizing.summary.closeCall(this);
    }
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

  /** The remote call this task or run belongs to, or {@code null}. */
  @Nullable
  LogicalTask remoteCallTask() {
    return recorded().remoteCall;
  }

  /** Whether {@code task} is the task that forked this task, or one it was forked through. */
  boolean isForkedThrough(LogicalTask task) {
    int ancestor = task.id();
    for (LogicalTask next = parent; next != null; next = next.parent) {
      if (next.id() == ancestor) {
        return true;
      }
    }
    return false;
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
   * a delivery forked inside a remote call another run of the call, summarized like the call.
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
          remoteCall = parent.remoteCall;
          summarizedBy = parent.summarizedBy; // a call of a summary: its runs obey the summary caps
          id = parent.id;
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
   * The deferred edge is stamped with the tick of the fork. A sink that cannot keep that tick gets
   * the edge at the fork instead, since a late stamp would move the call's start to its end.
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
        mint(trace.sinkSupportsEdgeTicks());
      }
    }
  }

  /** Sends the FORK edge that {@link #describeBoundedCall} held back, once, at the call's fork. */
  void emitDeferredFork() {
    if (forkPending == 1 && FORK_PENDING.compareAndSet(this, 1, 0)) {
      trace.emitEdge(parent.id, id, LogicalTaskSink.FORK, forkTicks);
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
    return CHILDREN.incrementAndGet(this) <= trace.maxChildren;
  }

  /**
   * Makes this task a member of the summary task of its parent's children past the cap, the remote
   * one for a remote call, else the local one: it reports that task's id and its runs are recorded
   * as the summary's own segments. Caller holds the monitor and saw {@code PENDING}.
   */
  private void joinSummary() {
    LogicalTask summaryOfParent = parent.summaryTask(taskType, remoteCall == this, forkTicks);
    if (summaryOfParent == null) {
      id = INLINE;
      return;
    }
    summaryOfParent.summary.addMember();
    summarizedBy = summaryOfParent;
    id = summaryOfParent.id;
  }

  /**
   * Returns the remote or local summary task of this parent's children past the cap, creating it on
   * first use.
   */
  @Nullable
  private LogicalTask summaryTask(
      @Nullable String memberType, boolean remote, long memberForkTicks) {
    LogicalTask existing = remote ? remoteSummaryTask : summaryTask;
    if (existing != null) {
      return existing;
    }
    synchronized (this) {
      existing = remote ? remoteSummaryTask : summaryTask;
      if (existing == null && trace.admitsTask()) {
        LogicalTask created = new LogicalTask(trace, this, memberForkTicks, id);
        created.id = trace.mintTaskId();
        created.taskType = memberType;
        created.summary = new Summary(created, remote);
        trace.emitEdge(id, created.id, LogicalTaskSink.FORK);
        trace.addSummary(created);
        existing = created;
        if (remote) {
          remoteSummaryTask = created;
        } else {
          summaryTask = created;
        }
      }
      return existing;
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
      summarizing.summary.addRun(this, spanId, startTicks, endTicks);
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
   * Called on a thread that runs this member inside an open segment of its own summary (a delivery
   * nested in another member's run): the nested run opens no segment, but it still ends the
   * member's outstanding window.
   */
  public void onNestedRun(long spanId, long startTicks) {
    LogicalTask summarizing = summarizedBy;
    if (summarizing != null) {
      summarizing.summary.takeWindow(this, spanId, startTicks);
    }
  }

  /**
   * At trace end, writes what this summary task still holds: a pending window, or a marker of its
   * last end or, if none of its members recorded anything, of its existence.
   */
  void flushSummary(long spanId) {
    Summary events = summary;
    if (events != null) {
      events.flushMarker(spanId);
    }
  }

  /**
   * The runs of the tasks past a parent's child cap, written as segments of one summary task on the
   * threads of the members that ran them. Type {@code summary:<members>:<type of the first member>}
   * counts the members joined when the event was written: a reader takes the largest count.
   *
   * <p>A remote summary also writes {@link LogicalTaskSink#OUTSTANDING_WINDOW} events, not busy
   * time: the union of its members' calls from fork to first run, one event per stretch of touching
   * time, written once a stretch apart from it arrives, the last window is taken or the trace ends.
   *
   * <p>Events go through the trace budget; the first one of a summary is free, so that the task has
   * a type. At most {@link #MAX_BUSY} busy and {@link #MAX_WINDOWS} window events are written; a
   * remote summary marks where it dropped either with an empty {@code BUDGET_EXHAUSTED} event.
   *
   * <p>A mark moves to an earlier drop at most {@link #MAX_MARKERS} times per kind; past that a
   * reader sees the drops start later. A window pending when a trace ends unflushed (swept) is lost
   * unmarked and reads as idle.
   *
   * <p>Dropped runs still advance the summary's last end: an empty busy segment there, written by a
   * member run once every call is closed, at most {@link #MAX_MARKERS} times, else at trace end.
   */
  static final class Summary {
    static final int MAX_BUSY = 512;
    static final int MAX_WINDOWS = 64;
    // end markers, and marks of each kind, written per summary at most; see the class javadoc
    static final int MAX_MARKERS = 8;
    private static final byte WINDOW_MARK =
        LogicalTaskSink.OUTSTANDING_WINDOW | LogicalTaskSink.BUDGET_EXHAUSTED;
    private static final byte BUSY_MARK = LogicalTaskSink.BUDGET_EXHAUSTED;

    private static final long NONE = Long.MAX_VALUE;

    private final LogicalTask task;
    private final boolean remote;
    private int members;
    // remote members whose window was taken, and whose call its transport closed
    private int windowsTaken;
    private int closedCalls;
    private int busyEvents;
    private int windowEvents;
    private int droppedEvents;
    private String type;
    private int typedMembers = -1;
    // the latest end of any run seen, and of any busy segment or end marker written
    private long seenEnd = Long.MIN_VALUE;
    private long writtenEnd = Long.MIN_VALUE;
    // the windows taken so far: sorted, disjoint and not touching, [covered[2i], covered[2i+1])
    private long[] covered = new long[0];
    // the part of covered not written yet, [pendingFrom, pendingTo), NONE if there is none
    private long pendingFrom = NONE;
    private long pendingTo;
    // the earliest start marked of a dropped window and of a dropped run; NONE before the first
    private long windowMarkFrom = NONE;
    private long busyMarkFrom = NONE;
    private int windowMarks;
    private int busyMarks;
    private int endMarkers;

    Summary(LogicalTask task, boolean remote) {
      this.task = task;
      this.remote = remote;
    }

    synchronized void addMember() {
      members++;
    }

    synchronized int droppedEvents() {
      return droppedEvents;
    }

    /** Records one run {@code [startTicks, endTicks]} of {@code member} as a busy segment. */
    synchronized void addRun(LogicalTask member, long spanId, long startTicks, long endTicks) {
      takeWindowLocked(member, spanId, startTicks);
      seenEnd = Math.max(seenEnd, endTicks);
      if (busyEvents < MAX_BUSY && admit()) {
        busyEvents++;
        writtenEnd = Math.max(writtenEnd, endTicks);
        long ready = member.readyTicks;
        boolean known = ready != READY_UNKNOWN;
        write(
            member,
            spanId,
            known ? ready : 0,
            startTicks,
            endTicks,
            known ? LogicalTaskSink.READY_KNOWN : 0);
      } else {
        droppedEvents++;
        if (remote && mark(member, spanId, startTicks, busyMarkFrom, busyMarks, BUSY_MARK)) {
          busyMarkFrom = startTicks;
          busyMarks++;
        }
      }
      // once every call is closed, callbacks may still run: the latest end so far may be the last
      if (remote
          && closedCalls == members
          && seenEnd > writtenEnd
          && endMarkers < MAX_MARKERS
          && admit()) {
        writeEndMarker(member, spanId);
      }
    }

    synchronized void takeWindow(LogicalTask member, long spanId, long startTicks) {
      takeWindowLocked(member, spanId, startTicks);
    }

    /** Counts {@code call}, a remote call member, as closed by its transport; idempotent. */
    synchronized void closeCall(LogicalTask call) {
      if (remote && !call.closeCounted) {
        call.closeCounted = true;
        closedCalls++;
      }
    }

    /**
     * Adds the window of {@code member}'s remote call, from its fork up to the start of its first
     * run (or the ready time of that run, if known); writes the pending window if it was the last
     * window outstanding.
     */
    private void takeWindowLocked(LogicalTask member, long spanId, long firstRunStart) {
      LogicalTask call = member.remoteCall != null ? member.remoteCall : member;
      if (!remote || call.windowTaken) {
        return;
      }
      call.windowTaken = true;
      windowsTaken++;
      long ready = member.readyTicks;
      if (ready != READY_UNKNOWN && ready < firstRunStart) {
        firstRunStart = ready; // the wait in the executor's queue is not outstanding remote time
      }
      addWindow(member, spanId, call.forkTicks, firstRunStart);
      if (windowsTaken == members) {
        flushWindow(member, spanId);
      }
    }

    /** Adds each part of {@code [from, to)} that no window covers to the pending window. */
    private void addWindow(LogicalTask member, long spanId, long from, long to) {
      if (to <= from) {
        return;
      }
      long[] pieces = new long[2 * (covered.length / 2 + 1)];
      int count = 0;
      long cursor = from;
      for (int i = 0; i < covered.length && cursor < to; i += 2) {
        if (covered[i + 1] <= cursor) {
          continue;
        }
        if (covered[i] >= to) {
          break;
        }
        if (covered[i] > cursor) {
          pieces[count++] = cursor;
          pieces[count++] = covered[i];
        }
        cursor = Math.max(cursor, covered[i + 1]);
      }
      if (cursor < to) {
        pieces[count++] = cursor;
        pieces[count++] = to;
      }
      for (int i = 0; i < count; i += 2) {
        long lo = pieces[i];
        long hi = pieces[i + 1];
        // pieces are disjoint from covered, so one touches the pending window only at an end
        if (pendingFrom != NONE && hi != pendingFrom && lo != pendingTo) {
          flushWindow(member, spanId);
        }
        if (windowMarkFrom != NONE) {
          // every later window would be dropped too; skipping cover keeps covered bounded
          markWindows(member, spanId, lo);
          continue;
        }
        if (pendingFrom == NONE) {
          pendingFrom = lo;
          pendingTo = hi;
        } else {
          pendingFrom = Math.min(pendingFrom, lo);
          pendingTo = Math.max(pendingTo, hi);
        }
        cover(lo, hi);
      }
    }

    /** Writes the pending window, or marks its start when the cap or the budget drops it. */
    private void flushWindow(LogicalTask member, long spanId) {
      if (pendingFrom == NONE) {
        return;
      }
      long from = pendingFrom;
      pendingFrom = NONE;
      if (windowEvents < MAX_WINDOWS && admit()) {
        windowEvents++;
        write(member, spanId, 0, from, pendingTo, LogicalTaskSink.OUTSTANDING_WINDOW);
      } else {
        droppedEvents++;
        markWindows(member, spanId, from);
      }
    }

    private void markWindows(LogicalTask member, long spanId, long from) {
      if (mark(member, spanId, from, windowMarkFrom, windowMarks, WINDOW_MARK)) {
        windowMarkFrom = from;
        windowMarks++;
      }
    }

    /**
     * Writes an empty event with {@code flags} at {@code from} if it is earlier than {@code last},
     * the kind's previous mark, and {@code written} is below the cap: a reader takes the earliest.
     * The first mark of a kind bypasses the budget, as without it the time it marks reads wrong.
     */
    private boolean mark(
        LogicalTask member, long spanId, long from, long last, int written, byte flags) {
      if (from >= last || written >= MAX_MARKERS || (last != NONE && !task.trace.tryEmit())) {
        return false;
      }
      write(member, spanId, 0, from, from, flags);
      return true;
    }

    /** Adds {@code [from, to)} to the covered windows, merging neighbours it touches. */
    private void cover(long from, long to) {
      long[] merged = new long[covered.length + 2];
      int n = 0;
      boolean placed = false;
      for (int i = 0; i < covered.length; i += 2) {
        long lo = covered[i];
        long hi = covered[i + 1];
        if (hi < from) {
          merged[n++] = lo;
          merged[n++] = hi;
        } else if (lo > to) {
          if (!placed) {
            merged[n++] = from;
            merged[n++] = to;
            placed = true;
          }
          merged[n++] = lo;
          merged[n++] = hi;
        } else {
          from = Math.min(from, lo);
          to = Math.max(to, hi);
        }
      }
      if (!placed) {
        merged[n++] = from;
        merged[n++] = to;
      }
      covered = n == merged.length ? merged : java.util.Arrays.copyOf(merged, n);
    }

    /** The first event of a summary is free, so that the analyzer learns its type. */
    private boolean admit() {
      return busyEvents + windowEvents == 0 || task.trace.tryEmit();
    }

    /** An empty segment at the latest member end, which no busy segment written reaches. */
    private void writeEndMarker(LogicalTask writer, long spanId) {
      writtenEnd = seenEnd;
      endMarkers++;
      write(writer, spanId, task.readyTicks, seenEnd, seenEnd, LogicalTaskSink.READY_KNOWN);
    }

    private void write(
        LogicalTask member, long spanId, long ready, long start, long end, int flags) {
      if (typedMembers != members) {
        String memberType = task.taskType != null ? task.taskType : "";
        type = LogicalTasks.SUMMARY_PREFIX + members + ':' + memberType;
        typedMembers = members;
      }
      String pool = member.poolId;
      task.trace.sink.recordLogicalTask(
          task.trace.localRootSpanId,
          spanId,
          task.id,
          type,
          pool != null ? pool : "",
          ready,
          start,
          end,
          (byte) flags);
    }

    /**
     * At trace end: writes a window still pending; a summary whose members recorded nothing gets
     * one empty segment; one whose latest run was dropped and that no member run ended gets an
     * empty segment at that end.
     */
    synchronized void flushMarker(long spanId) {
      flushWindow(task, spanId);
      if (busyEvents + windowEvents + droppedEvents > 0) {
        if (seenEnd > writtenEnd && admit()) {
          writeEndMarker(task, spanId);
        }
        return;
      }
      busyEvents++;
      write(
          task,
          spanId,
          task.readyTicks,
          task.readyTicks,
          task.readyTicks,
          LogicalTaskSink.READY_KNOWN);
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
