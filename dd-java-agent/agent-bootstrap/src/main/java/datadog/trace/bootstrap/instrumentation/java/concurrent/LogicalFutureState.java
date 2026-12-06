package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.JOIN_AND;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.JOIN_OR;

import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.api.LogicalTraceState;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.function.BiConsumer;
import javax.annotation.Nullable;

/**
 * CPA view of a sampled {@link CompletableFuture}: the task of the stage that completes it, the
 * future it relays ({@code thenCompose}), or the inputs of the join it stands for. A pending input
 * that nothing describes gets its edge from whoever completes it, through any completion path.
 *
 * <p>Limitation: the completer thread an edge names is the thread that ran the future's completion
 * callback, normally the completer. When another thread runs that callback, the edge names that
 * thread, not the completer.
 */
public final class LogicalFutureState {
  public static final ContextStore.Factory<LogicalFutureState> FACTORY = LogicalFutureState::new;

  /**
   * Inputs remembered per join. Later inputs of a task of the trace still get an edge, once per
   * distinct task (the members of a summary task share one); the rest get one from 0 (external).
   */
  static final int MAX_INPUTS = 256;

  /** Inputs past {@link #MAX_INPUTS} looked at for their task, which bounds the cost of a join. */
  static final int MAX_SCANNED_INPUTS = 4096;

  /** Relays and joins resolved per edge; deeper inputs are external. */
  private static final int MAX_DEPTH = 8;

  private static final String UNI_COMPOSE = "java.util.concurrent.CompletableFuture$UniCompose";
  private static final String UNI_COMPOSE_EXCEPTIONALLY = UNI_COMPOSE + "Exceptionally";

  // all fields are guarded by this; contention is limited to the futures of sampled traces
  private LogicalTraceState trace;
  private int stageTaskId;
  // a compose stage completes its future through the one its callback returns, known once it ran
  private boolean composed;
  private int relayTaskId;
  // weak: a pending relayed future or join input holds dependents that lead back to this key
  private WeakReference<CompletableFuture<?>> relay;
  private int[] joinTasks;
  private WeakReference<CompletableFuture<?>>[] joinRefs;
  private int joinOverflow;
  private byte joinKind;
  // Waiters of blocking waits on this future, one per waiting task: a wait reuses its own
  @Nullable private List<Waiter> waiters;
  // Waiters of the inputs that complete the stage of this future; weak: the source holds them
  @Nullable private List<WeakReference<Waiter>> inputWaiters;
  // the first task that entered a completion while a Waiter awaited it; cleared once consumed
  @Nullable private LogicalTask completer;

  private LogicalFutureState() {}

  /** Records that the task {@code taskId} of the current trace completes {@code future}. */
  public static void recordProducer(
      ContextStore<CompletableFuture, LogicalFutureState> store,
      CompletableFuture<?> future,
      int taskId) {
    recordStage(store, future, taskId, null);
  }

  /**
   * Records the open bounded client call of {@code span}, if any, as the task that completes {@code
   * future}: the call's response is what the future carries, though the thread that completes it
   * runs no task.
   */
  public static void recordClientCallProducer(
      ContextStore<CompletableFuture, LogicalFutureState> store,
      CompletableFuture<?> future,
      AgentSpan span) {
    LogicalTask call = future != null ? LogicalTasks.openClientCall(span) : null;
    if (call != null && call.ownsSegments()) {
      store.getOrCreate(future, FACTORY).setStage(call.trace(), call.id(), false);
    }
  }

  /** Records that the stage {@code completion}, run by the task {@code taskId}, completes it. */
  public static void recordStage(
      ContextStore<CompletableFuture, LogicalFutureState> store,
      CompletableFuture<?> future,
      int taskId,
      @Nullable Object completion) {
    if (taskId == 0 || future == null) {
      return;
    }
    LogicalTask current = LogicalTasks.currentTask();
    if (current != null) {
      String type = completion != null ? completion.getClass().getName() : null;
      boolean composed = UNI_COMPOSE.equals(type) || UNI_COMPOSE_EXCEPTIONALLY.equals(type);
      store.getOrCreate(future, FACTORY).setStage(current.trace(), taskId, composed);
    }
  }

  /** Records that {@code target} completes when {@code source} does ({@code UniRelay}). */
  public static void recordRelay(
      ContextStore<CompletableFuture, LogicalFutureState> store,
      CompletableFuture<?> target,
      CompletableFuture<?> source) {
    if (target == null || source == null) {
      return;
    }
    LogicalTask current = LogicalTasks.currentTask();
    if (current == null) {
      return;
    }
    LogicalTraceState trace = current.trace();
    int simple = simpleTaskIn(store, source, trace);
    store
        .getOrCreate(target, FACTORY)
        .setRelay(trace, simple > 0 ? simple : 0, simple > 0 ? null : source);
  }

  /**
   * Called when a combinator on {@code source} (and {@code other}, for two-input stages) returned
   * {@code result}: emits one edge per input towards the task of the stage completing {@code
   * result}. A stage that already ran inline in the caller has no task and gets no edge.
   */
  public static void onStage(
      ContextStore<CompletableFuture, LogicalFutureState> store,
      CompletableFuture<?> source,
      Object other,
      Object result,
      boolean all) {
    if (!(result instanceof CompletableFuture)) {
      return;
    }
    LogicalTask current = LogicalTasks.currentTask();
    if (current == null) {
      return;
    }
    LogicalTraceState trace = current.trace();
    LogicalFutureState state = store.get((CompletableFuture<?>) result);
    int stageTaskId = state != null ? state.stageTaskIn(trace) : 0;
    if (stageTaskId == 0) {
      return;
    }
    if (other == null) {
      List<Waiter> armed = new ArrayList<>(1);
      emitInput(store, trace, source, stageTaskId, COMPLETE, 0, armed);
      state.keepInputWaiters(trace, armed);
    } else {
      // the thread firing the stage may have completed only one input, and no state says which
      byte kind = all ? JOIN_AND : JOIN_OR;
      emitInput(store, trace, source, stageTaskId, kind, 0, null);
      emitInput(store, trace, other, stageTaskId, kind, 0, null);
    }
  }

  /**
   * Called by the thread that fires the stage of {@code dependent}, before the stage runs or is
   * dispatched: emits the edge of its input whose Waiter has not run, if that input completed. A
   * source that completes as a dependent runs its oldest stage before the Waiters registered after
   * it. Only a stage of one input has such a Waiter: the firing thread cannot be tied to one input
   * of a join.
   */
  public static void onDependentFire(
      ContextStore<CompletableFuture, LogicalFutureState> store, CompletableFuture<?> dependent) {
    LogicalFutureState state = dependent != null ? store.get(dependent) : null;
    if (state != null) {
      state.fireInputWaiters();
    }
  }

  /** Records {@code joined} as the AND ({@code allOf}) or OR ({@code anyOf}) join of inputs. */
  @SuppressWarnings("unchecked")
  public static void onJoin(
      ContextStore<CompletableFuture, LogicalFutureState> store,
      CompletableFuture<?>[] inputs,
      CompletableFuture<?> joined,
      boolean all) {
    if (inputs == null || joined == null) {
      return;
    }
    LogicalTask current = LogicalTasks.currentTask();
    if (current == null) {
      return;
    }
    LogicalTraceState trace = current.trace();
    int count = Math.min(inputs.length, MAX_INPUTS);
    int[] tasks = new int[count];
    WeakReference<CompletableFuture<?>>[] refs = null;
    for (int i = 0; i < count; i++) {
      CompletableFuture<?> input = inputs[i];
      int simple = input != null ? simpleTaskIn(store, input, trace) : 0;
      if (simple > 0) {
        tasks[i] = simple;
      } else if (simple < 0 || (input != null && !isDone(input))) {
        // a relay, a nested join or a pending input: resolved when a stage depends on the join
        if (refs == null) {
          refs = new WeakReference[count];
        }
        refs[i] = new WeakReference<CompletableFuture<?>>(input);
      } // else done with no producer in this trace: an external input (0)
    }
    int overflow = inputs.length - count;
    if (overflow > 0) {
      int[] extra = null;
      int extras = 0;
      int last = 0;
      for (int i = count; i < Math.min(inputs.length, MAX_SCANNED_INPUTS); i++) {
        int simple = inputs[i] != null ? simpleTaskIn(store, inputs[i], trace) : 0;
        if (simple <= 0) {
          continue; // stays an external input
        }
        if (simple != last && !contains(tasks, count, simple) && !contains(extra, extras, simple)) {
          if (extras == MAX_INPUTS) {
            continue;
          }
          if (extra == null) {
            extra = new int[16];
          } else if (extras == extra.length) {
            extra = Arrays.copyOf(extra, extras * 2);
          }
          extra[extras++] = simple;
          last = simple;
        }
        overflow--; // an edge from its task stands for this input
      }
      if (extras > 0) {
        tasks = Arrays.copyOf(tasks, count + extras);
        System.arraycopy(extra, 0, tasks, count, extras);
        if (refs != null) {
          refs = Arrays.copyOf(refs, tasks.length);
        }
      }
    }
    store
        .getOrCreate(joined, FACTORY)
        .setJoin(trace, tasks, refs, overflow, all ? JOIN_AND : JOIN_OR);
  }

  private static boolean contains(@Nullable int[] ids, int length, int id) {
    for (int i = 0; i < length; i++) {
      if (ids[i] == id) {
        return true;
      }
    }
    return false;
  }

  /**
   * Returns the task of the one stage known to complete {@code future} (> 0), -1 when a relay or
   * join needs resolving later, and 0 when nothing in {@code trace} describes it.
   */
  private static int simpleTaskIn(
      ContextStore<CompletableFuture, LogicalFutureState> store,
      CompletableFuture<?> future,
      LogicalTraceState trace) {
    LogicalFutureState state = store.get(future);
    return state != null ? state.simpleTaskIn(trace) : 0;
  }

  /**
   * Names the current task as the completer of {@code future} when it enters a completion while a
   * {@link Waiter} awaits it. The JDK wakes a blocked waiter before the completer has run the
   * dependents behind it, and the woken thread runs them itself, so a Waiter cannot tell its
   * completer from the thread it runs on. A no-op for a future without an awaiting Waiter.
   */
  public static void onCompleteEnter(
      ContextStore<CompletableFuture, LogicalFutureState> store, CompletableFuture<?> future) {
    LogicalFutureState state = store.get(future);
    if (state != null && state.hasAwaitingWaiter(true)) {
      LogicalTask task = LogicalTasks.currentTask();
      if (task != null) {
        state.nameCompleter(task);
      }
    }
  }

  /** The first entry wins: a later one is a helper thread or a completer that lost the race. */
  synchronized void nameCompleter(LogicalTask task) {
    if (completer == null && hasAwaitingWaiter(true)) {
      completer = task;
    }
  }

  /**
   * Whether a Waiter awaits a completion; {@code pendingOnly} also requires its future not to be
   * done: a task entering a late {@code complete()} on a done future completes nothing.
   */
  private synchronized boolean hasAwaitingWaiter(boolean pendingOnly) {
    if (waiters != null) {
      for (int i = 0; i < waiters.size(); i++) {
        Waiter waiter = waiters.get(i);
        if (waiter.awaiting() && !(pendingOnly && isDone(waiter.future))) {
          return true;
        }
      }
    }
    return false;
  }

  @Nullable
  synchronized LogicalTask namedCompleter() {
    return completer;
  }

  /**
   * Called by a Waiter that has left {@code ARMED}/{@code ENDING}; the name stays while another
   * Waiter of this future still awaits the completion, and the last one clears it.
   */
  private synchronized void forgetCompleter() {
    if (!hasAwaitingWaiter(false)) {
      completer = null;
    }
  }

  /**
   * Starts the CPA wait of {@code waiting} on the pending {@code future}. A future nothing
   * describes (a promise completed by application code), and each pending input of a join that
   * nothing describes, gets a {@link Waiter}: it names the completer's task when the future
   * completes, so the waiting task gets that edge instead of none (a promise) or one from 0 at wake
   * (an input).
   *
   * @return the token to pass to {@link #onWaitEnd}: {@code waiting}, or a {@link WaitWatch} of the
   *     futures a Waiter now covers
   */
  public static Object onWaitStart(
      ContextStore<CompletableFuture, LogicalFutureState> store,
      CompletableFuture<?> future,
      LogicalTask waiting) {
    try {
      LogicalTraceState trace = waiting.trace();
      LogicalFutureState state = store.get(future);
      if (state == null || !state.describes()) {
        if (LogicalTasks.inActiveClientCall()) {
          // the call completes the wait at the wake; a Waiter would add an edge from the completer
          return waiting;
        }
        Waiter waiter = watch(store, trace, future, waiting.id(), COMPLETE, 0);
        return new WaitWatch(waiting, future, null, waiter);
      }
      List<Waiter> waiters = new ArrayList<>();
      List<CompletableFuture<?>> inputs =
          state.watchPendingInputs(store, trace, waiting.id(), waiters);
      return inputs != null ? new WaitWatch(waiting, null, inputs, waiters) : waiting;
    } catch (RuntimeException e) {
      return waiting; // the wait must still end through onWaitEnd
    }
  }

  /**
   * Returns the waiting task of an {@link #onWaitStart} token, or {@code null} for another token.
   */
  @Nullable
  public static LogicalTask waitingTask(@Nullable Object token) {
    if (token instanceof WaitWatch) {
      return ((WaitWatch) token).waiting;
    }
    return token instanceof LogicalTask ? (LogicalTask) token : null;
  }

  /**
   * Ends the CPA wait of the {@link #onWaitStart} token {@code token} on {@code future}: the edges
   * its state describes (one per join input, else one COMPLETE from its producer) into the waiting
   * task, stamped at wake, then its segment reopens. Futures a Waiter covers get no edge here. No
   * edge for a future without a known producer or not done (timeout). The wait's Waiters on futures
   * still pending disarm: their later completion is no longer what the task waited for.
   */
  public static void onWaitEnd(
      ContextStore<CompletableFuture, LogicalFutureState> store,
      CompletableFuture<?> future,
      Object token) {
    LogicalTask waiting = waitingTask(token);
    if (waiting == null) {
      return;
    }
    try {
      WaitWatch watch = token instanceof WaitWatch ? (WaitWatch) token : null;
      // a blocking client call (its span is active here) ends this wait, not the future's producer
      if (isDone(future)
          && (watch == null || watch.future != future)
          && !LogicalTasks.completeWaitFromActiveCall(waiting)) {
        emitKnown(
            store,
            waiting.trace(),
            future,
            waiting.id(),
            COMPLETE,
            0,
            watch != null ? watch.inputs : null,
            null);
      }
    } finally {
      if (token instanceof WaitWatch) {
        ((WaitWatch) token).disarmPending();
      }
      LogicalTasks.endWait(waiting);
    }
  }

  /** {@link #onWaitStart} token of a wait whose future or join inputs a {@link Waiter} covers. */
  static final class WaitWatch {
    final LogicalTask waiting;
    // the waited future itself, when it is covered
    @Nullable final CompletableFuture<?> future;
    // the covered inputs of the waited join
    @Nullable final List<CompletableFuture<?>> inputs;
    // the Waiters this wait armed
    private final List<Waiter> waiters;

    WaitWatch(
        LogicalTask waiting,
        @Nullable CompletableFuture<?> future,
        @Nullable List<CompletableFuture<?>> inputs,
        List<Waiter> waiters) {
      this.waiting = waiting;
      this.future = future;
      this.inputs = inputs;
      this.waiters = waiters;
    }

    WaitWatch(
        LogicalTask waiting,
        @Nullable CompletableFuture<?> future,
        @Nullable List<CompletableFuture<?>> inputs,
        Waiter waiter) {
      this(waiting, future, inputs, new ArrayList<>(1));
      waiters.add(waiter);
    }

    /** A Waiter whose future is done fires or has fired; one still pending must not. */
    void disarmPending() {
      for (Waiter waiter : waiters) {
        waiter.disarmIfPending();
      }
    }
  }

  /**
   * Registers a {@link Waiter} into {@code toTaskId} on each pending input of this join that
   * nothing describes; returns those inputs, or {@code null} for none or no join of {@code trace}.
   */
  @Nullable
  private List<CompletableFuture<?>> watchPendingInputs(
      ContextStore<CompletableFuture, LogicalFutureState> store,
      LogicalTraceState expected,
      int toTaskId,
      List<Waiter> armed) {
    WeakReference<CompletableFuture<?>>[] refs;
    byte kind;
    synchronized (this) {
      if (trace != expected || joinTasks == null || joinRefs == null) {
        return null;
      }
      refs = joinRefs;
      kind = joinKind;
    }
    List<CompletableFuture<?>> watched = null;
    for (WeakReference<CompletableFuture<?>> ref : refs) {
      CompletableFuture<?> input = ref != null ? ref.get() : null;
      LogicalFutureState inputState = input != null ? store.get(input) : null;
      if (input != null && (inputState == null || !inputState.describes()) && !isDone(input)) {
        armed.add(watch(store, expected, input, toTaskId, kind, 1));
        if (watched == null) {
          watched = new ArrayList<>();
        }
        watched.add(input);
      }
    }
    return watched;
  }

  /**
   * Arms a {@link Waiter} of a blocking wait on {@code future}: the waiting task's own, kept from
   * its earlier waits on it, so a polling {@code get(timeout)} adds one dependent, not one per
   * call.
   */
  static Waiter watch(
      ContextStore<CompletableFuture, LogicalFutureState> store,
      LogicalTraceState trace,
      CompletableFuture<?> future,
      int toTaskId,
      byte kind,
      int depth) {
    LogicalFutureState state = store.getOrCreate(future, FACTORY);
    Waiter waiter = state.rearmWaiter(trace, toTaskId, kind);
    if (waiter == null) {
      waiter = Waiter.register(store, trace, future, toTaskId, kind, depth);
      state.keepWaiter(waiter);
    }
    return waiter;
  }

  /**
   * Keeps the Waiters armed for the inputs of the stage of this future, which is of {@code trace}.
   */
  private synchronized void keepInputWaiters(LogicalTraceState expected, List<Waiter> armed) {
    if (trace != expected || armed.isEmpty()) {
      return;
    }
    List<WeakReference<Waiter>> kept = new ArrayList<>(armed.size());
    for (Waiter waiter : armed) {
      kept.add(new WeakReference<>(waiter));
    }
    inputWaiters = kept;
  }

  /** Fires the Waiters of the inputs of this stage that completed and have not run yet. */
  private void fireInputWaiters() {
    List<WeakReference<Waiter>> kept;
    synchronized (this) {
      kept = inputWaiters; // set once per stage and never changed after
    }
    if (kept == null) {
      return;
    }
    for (WeakReference<Waiter> ref : kept) {
      Waiter waiter = ref.get();
      if (waiter != null) {
        waiter.fireIfDone();
      }
    }
  }

  /** Whether this state describes how its future completes, as opposed to only keeping Waiters. */
  private synchronized boolean describes() {
    return trace != null;
  }

  /** Re-arms and returns the unfired Waiter of the wait of {@code toTaskId}, or {@code null}. */
  @Nullable
  private synchronized Waiter rearmWaiter(LogicalTraceState expected, int toTaskId, byte kind) {
    if (waiters != null) {
      for (Waiter waiter : waiters) {
        if (waiter.rearm(expected, toTaskId, kind)) {
          return waiter;
        }
      }
    }
    return null;
  }

  private synchronized void keepWaiter(Waiter waiter) {
    if (waiters == null) {
      waiters = new ArrayList<>(1);
    }
    waiters.removeIf(Waiter::fired); // those of completed futures are spent
    waiters.add(waiter);
  }

  /**
   * Emits the edges from {@code input} into {@code toTaskId}, now or once the input completes; the
   * Waiters it arms are added to {@code armed}, when given.
   */
  static void emitInput(
      ContextStore<CompletableFuture, LogicalFutureState> store,
      LogicalTraceState trace,
      @Nullable Object input,
      int toTaskId,
      byte kind,
      int depth,
      @Nullable List<Waiter> armed) {
    if (!(input instanceof CompletableFuture) || depth > MAX_DEPTH) {
      trace.emitEdge(0, toTaskId, kind); // a foreign CompletionStage is an external input
      return;
    }
    CompletableFuture<?> future = (CompletableFuture<?>) input;
    if (emitKnown(store, trace, future, toTaskId, kind, depth, null, armed)) {
      return;
    }
    if (isDone(future)) {
      trace.emitEdge(0, toTaskId, kind);
    } else {
      Waiter waiter = Waiter.register(store, trace, future, toTaskId, kind, depth);
      if (armed != null) {
        armed.add(waiter);
      }
    }
  }

  /**
   * Emits the edges that the state of {@code future} describes, leaving out the join inputs in
   * {@code covered} (a Waiter emits theirs); false if it describes none. The Waiter it arms for a
   * relay chain is added to {@code armed}, when given; a join arms none there.
   */
  private static boolean emitKnown(
      ContextStore<CompletableFuture, LogicalFutureState> store,
      LogicalTraceState trace,
      CompletableFuture<?> future,
      int toTaskId,
      byte kind,
      int depth,
      @Nullable List<CompletableFuture<?>> covered,
      @Nullable List<Waiter> armed) {
    LogicalFutureState state = store.get(future);
    if (state == null) {
      return false;
    }
    int stage;
    boolean composed;
    int relayTask;
    CompletableFuture<?> relayed;
    int[] tasks;
    WeakReference<CompletableFuture<?>>[] refs;
    int overflow;
    byte inputKind;
    synchronized (state) {
      if (state.trace != trace) {
        return false;
      }
      stage = state.stageTaskId;
      composed = state.composed;
      relayTask = state.relayTaskId;
      relayed = state.relay != null ? state.relay.get() : null;
      tasks = state.joinTasks;
      refs = state.joinRefs;
      overflow = state.joinOverflow;
      inputKind = state.joinKind;
    }
    if (tasks != null) {
      // inputs of a nested join keep that join's kind, so an AND over ORs stays exact
      for (int i = 0; i < tasks.length; i++) {
        CompletableFuture<?> input = refs != null && refs[i] != null ? refs[i].get() : null;
        if (input != null) {
          if (covered == null || !containsIdentity(covered, input)) {
            // not armed: the thread firing the stage completed at most one of the join's inputs
            emitInput(store, trace, input, toTaskId, inputKind, depth + 1, null);
          }
        } else {
          trace.emitEdge(tasks[i], toTaskId, inputKind);
        }
      }
      for (int i = 0; i < overflow; i++) {
        trace.emitEdge(0, toTaskId, inputKind);
      }
      return true;
    }
    if (relayTask != 0) {
      trace.emitEdge(relayTask, toTaskId, kind);
      return true;
    }
    if (relayed != null) {
      emitInput(store, trace, relayed, toTaskId, kind, depth + 1, armed);
      return true;
    }
    if (composed && !isDone(future)) {
      return false; // the relayed future is unknown until the compose callback ran
    }
    if (stage != 0) {
      trace.emitEdge(stage, toTaskId, kind);
      return true;
    }
    return false;
  }

  private static boolean containsIdentity(List<CompletableFuture<?>> list, CompletableFuture<?> f) {
    for (CompletableFuture<?> x : list) {
      if (x == f) {
        return true;
      }
    }
    return false;
  }

  /** {@code isDone()} that treats futures refusing it (JDK {@code MinimalStage}) as pending. */
  private static boolean isDone(CompletableFuture<?> future) {
    try {
      return future.isDone();
    } catch (UnsupportedOperationException e) {
      return false;
    }
  }

  /** Caller holds the monitor; a future reused by another trace forgets the previous one. */
  private void reset(LogicalTraceState trace) {
    if (this.trace != trace) {
      this.trace = trace;
      stageTaskId = 0;
      composed = false;
      relayTaskId = 0;
      relay = null;
      joinTasks = null;
      joinRefs = null;
      joinOverflow = 0;
      inputWaiters = null;
    }
  }

  private synchronized void setStage(LogicalTraceState trace, int taskId, boolean composed) {
    reset(trace);
    this.stageTaskId = taskId;
    this.composed = composed;
  }

  private synchronized void setRelay(
      LogicalTraceState trace, int taskId, @Nullable CompletableFuture<?> source) {
    reset(trace);
    this.relayTaskId = taskId;
    this.relay = source != null ? new WeakReference<CompletableFuture<?>>(source) : null;
  }

  private synchronized void setJoin(
      LogicalTraceState trace,
      int[] tasks,
      WeakReference<CompletableFuture<?>>[] refs,
      int overflow,
      byte kind) {
    reset(trace);
    this.joinTasks = tasks;
    this.joinRefs = refs;
    this.joinOverflow = overflow;
    this.joinKind = kind;
  }

  private synchronized int stageTaskIn(LogicalTraceState expected) {
    return trace == expected ? stageTaskId : 0;
  }

  private synchronized int simpleTaskIn(LogicalTraceState expected) {
    if (trace != expected) {
      return 0;
    }
    if (joinTasks != null || relay != null || composed) {
      return -1;
    }
    return relayTaskId != 0 ? relayTaskId : stageTaskId;
  }

  /**
   * Dependent of a pending input that nothing describes. It runs on the thread that completes the
   * input, through a public {@code complete*} or a JDK-internal path, and names that thread's task
   * as the source. It captures no context, so it is not a CPA task itself.
   *
   * <p>One atomic state decides every edge: {@link #accept} fires from {@code ARMED} once, and a
   * wait that ended on a pending future leaves it {@code DISARMED} through {@code ENDING}, so no
   * completion lands in a wait that has ended and none is emitted twice.
   */
  static final class Waiter
      implements BiConsumer<Object, Throwable>, SkipCompletableFutureContextCapture {
    private static final AtomicIntegerFieldUpdater<Waiter> STATE =
        AtomicIntegerFieldUpdater.newUpdater(Waiter.class, "state");
    // no wait to complete into: a later wait may arm it again
    private static final int DISARMED = 0;
    // the wait is in progress: a completion emits its edge
    private static final int ARMED = 1;
    // the wait ended and its disarming is deciding whether the future was done at that point
    private static final int ENDING = 2;
    // the completer ran while ENDING and parked its task in deferredCompleter for the disarming
    private static final int DEFERRED = 3;
    // the future completed: spent
    private static final int FIRED = 4;

    private final ContextStore<CompletableFuture, LogicalFutureState> store;
    // read only by the winner of ARMED -> FIRED (or the disarming that reverts ENDING), and null
    // while DISARMED so a Waiter, still a dependent of the future, does not keep the trace alive
    @Nullable private volatile LogicalTraceState trace;
    private final CompletableFuture<?> future;
    private final int toTaskId;
    private final byte kind;
    private final int depth;
    // set while registering: a completion racing the registration is an already-done input
    private volatile Thread registrar = Thread.currentThread();
    private volatile int state = ARMED;
    // written by the completer before its ENDING -> DEFERRED, read by the disarming after it
    @Nullable private volatile LogicalTask deferredCompleter;

    private Waiter(
        ContextStore<CompletableFuture, LogicalFutureState> store,
        LogicalTraceState trace,
        CompletableFuture<?> future,
        int toTaskId,
        byte kind,
        int depth) {
      this.store = store;
      this.trace = trace;
      this.future = future;
      this.toTaskId = toTaskId;
      this.kind = kind;
      this.depth = depth;
    }

    static Waiter register(
        ContextStore<CompletableFuture, LogicalFutureState> store,
        LogicalTraceState trace,
        CompletableFuture<?> future,
        int toTaskId,
        byte kind,
        int depth) {
      Waiter waiter = new Waiter(store, trace, future, toTaskId, kind, depth);
      try {
        future.whenComplete(waiter);
      } catch (RuntimeException e) {
        STATE.set(waiter, FIRED); // never registered: nothing will complete it
        trace.emitEdge(0, toTaskId, kind); // a subclass refusing dependents: an external input
      } finally {
        waiter.registrar = null;
      }
      return waiter;
    }

    boolean fired() {
      return state == FIRED;
    }

    /** Whether a completion now emits (or defers) an edge: armed, or deciding in its ending. */
    boolean awaiting() {
      int current = state;
      return current == ARMED || current == ENDING;
    }

    /** Fires this Waiter as its future's completion would, if done and not yet run; once only. */
    void fireIfDone() {
      if (state == ARMED && isDone(future)) {
        fire(false);
      }
    }

    /** Arms this Waiter again for a wait of {@code toTaskId}; false if it is not that wait's. */
    boolean rearm(LogicalTraceState expected, int toTaskId, byte kind) {
      return rearm(expected, toTaskId, kind, () -> {});
    }

    /**
     * {@code afterTraceWrite} runs after the trace is written and before the arming commits (test
     * seam). A completer in that window fires the still disarmed Waiter silently, so the arming
     * fails and the caller's replacement Waiter emits the wait's only edge.
     */
    boolean rearm(LogicalTraceState expected, int toTaskId, byte kind, Runnable afterTraceWrite) {
      if (this.toTaskId != toTaskId || this.kind != kind) {
        return false;
      }
      int current = state;
      if (current == ARMED) {
        return trace == expected;
      }
      if (current != DISARMED) {
        return false; // spent, or its disarming is still deciding
      }
      // a disarmed Waiter fits any trace whose wait has these ids; depth is not compared
      trace = expected;
      afterTraceWrite.run();
      if (STATE.compareAndSet(this, DISARMED, ARMED)) {
        return true;
      }
      trace = null;
      return false;
    }

    void disarmIfPending() {
      disarmIfPending(() -> {}, () -> {});
    }

    /**
     * The wait of this Waiter ended. A future still pending then is not what the task waited for:
     * its later completion emits nothing. A done one ended the wait, so its completion (maybe not
     * run yet) keeps its edge.
     *
     * <p>{@code afterEnding} and {@code afterPendingCheck} run after the state became {@code
     * ENDING} and after the pending check (test seams): a completion in the first window belongs to
     * the wait, one in the second came after it.
     */
    void disarmIfPending(Runnable afterEnding, Runnable afterPendingCheck) {
      if (!STATE.compareAndSet(this, ARMED, ENDING)) {
        return; // fired already (its edge is out), or not armed
      }
      afterEnding.run();
      boolean pending = !isDone(future);
      afterPendingCheck.run();
      if (pending) {
        trace = null;
        if (!STATE.compareAndSet(this, ENDING, DISARMED)) {
          deferredCompleter = null; // completed after the wait ended: no edge
          STATE.set(this, FIRED);
        }
        forgetCompleter(); // named by a completion that did not belong to the ended wait
      } else if (!STATE.compareAndSet(this, ENDING, ARMED)) {
        // the completer ran in the ENDING window and left its edge to this disarming
        LogicalTask completer = deferredCompleter;
        deferredCompleter = null;
        LogicalTraceState armed = trace;
        STATE.set(this, FIRED);
        emit(armed, completer, false); // the waiting thread emits it, not the completer
      }
    }

    @Override
    public void accept(Object value, Throwable error) {
      fire(true);
    }

    // the JDK's callback (completerRuns) runs on the thread that ran the future's completion
    // callback, normally the completer
    private void fire(boolean completerRuns) {
      for (; ; ) {
        switch (state) {
          case ARMED:
            boolean registering = registrar == Thread.currentThread();
            LogicalTask by = completer();
            if (STATE.compareAndSet(this, ARMED, FIRED)) {
              emit(trace, by, completerRuns && !registering);
              return;
            }
            break;
          case DISARMED:
            if (STATE.compareAndSet(this, DISARMED, FIRED)) {
              return;
            }
            break;
          case ENDING:
            deferredCompleter = completer();
            if (STATE.compareAndSet(this, ENDING, DEFERRED)) {
              return;
            }
            break;
          default:
            return; // DEFERRED or FIRED: the future completes once
        }
      }
    }

    /**
     * The task that completes the future: the one that entered its completion, else the task of the
     * running thread. Neither is the waiting task itself, which blocks and cannot complete what it
     * waits on: a Waiter that the woken waiter runs, with no completer named, has an unknown one.
     */
    @Nullable
    private LogicalTask completer() {
      if (registrar == Thread.currentThread()) {
        return null;
      }
      LogicalFutureState named = store.get(future);
      LogicalTask task = named != null ? named.namedCompleter() : null;
      if (task == null || isWaitingTask(task)) {
        task = LogicalTasks.currentTask();
      }
      return task == null || isWaitingTask(task) ? null : task;
    }

    private void forgetCompleter() {
      LogicalFutureState named = store.get(future);
      if (named != null) {
        named.forgetCompleter();
      }
    }

    private boolean isWaitingTask(LogicalTask task) {
      return task.id() == toTaskId && task.trace() == trace;
    }

    // completerThread: the calling thread completed the future, so an edge from 0 names it
    private void emit(
        LogicalTraceState armed, @Nullable LogicalTask completer, boolean completerThread) {
      forgetCompleter();
      // a compose's relayed future is known by now
      if (emitKnown(store, armed, future, toTaskId, kind, depth, null, null)) {
        return;
      }
      if (completer != null && completer.trace() == armed) {
        armed.emitEdge(completer.id(), toTaskId, kind);
      } else if (completerThread) {
        armed.emitEdgeByCompleter(0, toTaskId, kind);
      } else {
        armed.emitEdge(0, toTaskId, kind);
      }
    }
  }
}
