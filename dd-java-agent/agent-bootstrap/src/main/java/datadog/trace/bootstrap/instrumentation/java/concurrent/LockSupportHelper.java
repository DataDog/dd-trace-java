// Copyright 2026 Datadog, Inc.
package datadog.trace.bootstrap.instrumentation.java.concurrent;

import datadog.environment.ThreadSupport;
import datadog.trace.bootstrap.WeakMap;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.api.ProfilerContext;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import java.util.function.LongSupplier;

/** Helper for profiling {@code LockSupport.park*} intervals from bootstrap instrumentation. */
public final class LockSupportHelper {
  static final int MAX_UNPARKING_STATES = 50_000;

  /** Power of two; see {@link #TRACED_PARKS}. */
  private static final int TRACED_PARK_SLOTS = 4096;

  private static final AtomicLongFieldUpdater<UnparkState> UNBLOCKING_SPAN_ID =
      AtomicLongFieldUpdater.newUpdater(UnparkState.class, "unblockingSpanId");

  private static final AtomicReferenceFieldUpdater<UnparkState, TracedWaits.Unblocker> UNBLOCKER =
      AtomicReferenceFieldUpdater.newUpdater(
          UnparkState.class, TracedWaits.Unblocker.class, "unblocker");

  /** {@link UnparkState#unblocker} of a traced park that no unpark has ended yet. */
  static final TracedWaits.Unblocker WAITING = new TracedWaits.Unblocker(0L, 0L, 0);

  /** {@link UnparkState#unblocker} of a traced park ended by a thread running no sampled task. */
  static final TracedWaits.Unblocker UNTRACED = new TracedWaits.Unblocker(0L, 0L, 0);

  /**
   * Traced parks in progress per thread-id slot (shared slots: non-zero means "maybe"), so an
   * unparker outside any sampled task looks its target up only while that target may wait.
   */
  private static final AtomicIntegerArray TRACED_PARKS = new AtomicIntegerArray(TRACED_PARK_SLOTS);

  private static final AtomicLong REFUSED_STATES = new AtomicLong();

  /**
   * The park hooks' clocks. Anonymous classes, not lambdas: LockSupport callers re-enter this class
   * during its initialization, and a lambda would link an invokedynamic call site there.
   */
  private static final LongSupplier NANOS =
      new LongSupplier() {
        @Override
        public long getAsLong() {
          return System.nanoTime();
        }
      };

  private static final LongSupplier MILLIS =
      new LongSupplier() {
        @Override
        public long getAsLong() {
          return System.currentTimeMillis();
        }
      };

  /**
   * Best-effort association between a parked thread and the most recent {@code unpark} caller's
   * active span. Weak keys avoid retaining terminated threads and each target reuses a primitive
   * state holder to avoid boxing span identifiers.
   *
   * <p>Created on first use, not in {@code <clinit>}: the {@link WeakMap} supplier is only
   * registered by the agent installer, and loading every bootstrap class must not need it. Building
   * the map itself parks and unparks threads, so the instrumented {@code LockSupport} methods can
   * re-enter {@link #unparkingStates()} on the thread creating it. A {@code null} return is
   * therefore a legal observation meaning "creation still in progress", and every reader must
   * tolerate it.
   */
  private static volatile WeakMap<Thread, UnparkState> unparkingStates;

  /** Set while the creating thread builds the map, so that its re-entrant call returns null. */
  private static boolean creatingUnparkingStates;

  static WeakMap<Thread, UnparkState> unparkingStates() {
    WeakMap<Thread, UnparkState> states = unparkingStates;
    return states != null ? states : createUnparkingStates();
  }

  @SuppressFBWarnings(
      value = "USO_UNSAFE_STATIC_METHOD_SYNCHRONIZATION",
      justification = "Agent-internal class; its lock does not escape to application code")
  private static synchronized WeakMap<Thread, UnparkState> createUnparkingStates() {
    if (unparkingStates == null && !creatingUnparkingStates) {
      creatingUnparkingStates = true;
      try {
        unparkingStates = WeakMap.Supplier.newWeakMap();
      } finally {
        creatingUnparkingStates = false;
      }
    }
    return unparkingStates;
  }

  static final class UnparkState {
    volatile long unblockingSpanId;

    /**
     * {@code null} outside a traced park of the thread, {@link #WAITING} from its start until the
     * first unpark, then that unparker: later unparks of the same park did not end it.
     */
    volatile TracedWaits.Unblocker unblocker;
  }

  private LockSupportHelper() {}

  /** Returns the profiling integration when it accepts ownership of the park interval. */
  public static ProfilingContextIntegration parkEnter() {
    return parkEnter(AgentTracer.get().getProfilingContext());
  }

  static ProfilingContextIntegration parkEnter(ProfilingContextIntegration profiling) {
    if (profiling == null) {
      return null;
    }
    try {
      return profiling.parkEnter() ? profiling : null;
    } catch (Throwable ignored) {
      return null;
    }
  }

  /** Drains unpark attribution and balances an accepted park entry. */
  public static void parkExit(ProfilingContextIntegration profiling, long blockerHash) {
    parkExit(profiling, blockerHash, unparkingStates());
  }

  static void parkExit(
      ProfilingContextIntegration profiling,
      long blockerHash,
      WeakMap<Thread, UnparkState> unparkingState) {
    if (profiling == null) {
      return;
    }
    UnparkState state = getUnparkState(unparkingState, Thread.currentThread());
    long unblockingSpanId = state == null ? 0L : UNBLOCKING_SPAN_ID.getAndSet(state, 0L);
    parkExit(profiling, blockerHash, unblockingSpanId);
  }

  /**
   * Guards against {@code unparkingState} still being {@code null} during recursive class
   * initialization. Shared by {@link #parkExit} and {@link #recordUnpark} so both methods use the
   * same null-safety idiom.
   */
  private static UnparkState getUnparkState(
      WeakMap<Thread, UnparkState> unparkingState, Thread thread) {
    return unparkingState == null ? null : unparkingState.get(thread);
  }

  static void parkExit(
      ProfilingContextIntegration profiling, long blockerHash, long unblockingSpanId) {
    if (profiling == null) {
      return;
    }
    try {
      profiling.parkExit(blockerHash, unblockingSpanId);
    } catch (Throwable ignored) {
    }
  }

  /**
   * Records the latest unpark caller for {@code thread} for the owned TaskBlock producers (an
   * untraced call clears an older traced caller), and the first unparker of a traced park.
   */
  public static void recordUnpark(Thread thread) {
    if (thread == null) {
      return;
    }
    // unpark is extremely hot: the gates below allocate nothing and skip the active span lookup
    // (which installs a scope stack thread local on every unparking thread) unless a consumer
    // exists: a sampled CPA task, or the owned TaskBlock producers, which take platform threads.
    ProfilingContextIntegration profiling = AgentTracer.get().getProfilingContext();
    if (profiling == null) {
      return;
    }
    boolean traced = LogicalTasks.mayRunSampledTask() && profiling.isTracedTaskBlockEnabled();
    boolean attributed = profiling.isUnparkAttributionEnabled() && !ThreadSupport.isVirtual(thread);
    if (traced || attributed) {
      recordUnpark(thread, unparkingStates(), traced, attributed);
    } else if (TRACED_PARKS.get(slotOf(thread)) != 0) {
      wakeTracedPark(getUnparkState(unparkingStates(), thread), UNTRACED);
    }
  }

  static void recordUnpark(Thread thread, WeakMap<Thread, UnparkState> unparkingState) {
    recordUnpark(thread, unparkingState, false, true);
  }

  static void recordUnpark(
      Thread thread,
      WeakMap<Thread, UnparkState> unparkingState,
      boolean traced,
      boolean attributed) {
    if (thread == null || unparkingState == null) {
      return;
    }
    AgentSpan span = AgentTracer.activeSpan();
    AgentSpanContext context = span == null ? null : span.spanContext();
    boolean profiled = context instanceof ProfilerContext;
    long spanId = profiled ? ((ProfilerContext) context).getSpanId() : 0L;
    // without attribution the state only serves a traced park, which counts itself in before it
    // sets WAITING: a target counted out holds no WAITING park an unpark could end
    UnparkState state =
        attributed || TRACED_PARKS.get(slotOf(thread)) != 0
            ? getUnparkState(unparkingState, thread)
            : null;
    if (attributed) {
      if (state == null && profiled) {
        state = newUnparkState(unparkingState, thread);
      }
      if (state != null) {
        UNBLOCKING_SPAN_ID.set(state, spanId);
      }
    }
    // only a traced park creates the state CPA reads, so a target outside one gets no entry
    if (state != null && state.unblocker == WAITING) {
      TracedWaits.Unblocker unblocker =
          traced && profiled ? TracedWaits.Unblocker.ofCurrentTask(spanId) : null;
      if (unblocker == null) {
        wakeTracedPark(state, UNTRACED);
      } else {
        wakeTracedParkIfParked(state, thread, unblocker);
      }
    }
  }

  /**
   * Names {@code unblocker} as the waker of the park, unless {@code thread} is not parked: it
   * already left the park (a timeout or an untraced wake) or has not reached it, and an unpark then
   * ends no park. A park that unpark reaches first returns at once, too short to be reported.
   *
   * @return whether the unblocker was recorded
   */
  static boolean wakeTracedParkIfParked(
      UnparkState state, Thread thread, TracedWaits.Unblocker unblocker) {
    Thread.State threadState = thread.getState();
    if (threadState != Thread.State.WAITING && threadState != Thread.State.TIMED_WAITING) {
      return false;
    }
    return UNBLOCKER.compareAndSet(state, WAITING, unblocker);
  }

  private static void wakeTracedPark(UnparkState state, TracedWaits.Unblocker unblocker) {
    if (state != null) {
      UNBLOCKER.compareAndSet(state, WAITING, unblocker);
    }
  }

  private static UnparkState newUnparkState(
      WeakMap<Thread, UnparkState> unparkingState, Thread thread) {
    if (unparkingState.size() >= MAX_UNPARKING_STATES) {
      REFUSED_STATES.incrementAndGet();
      reportRefusedState();
      return null;
    }
    unparkingState.putIfAbsent(thread, new UnparkState());
    return getUnparkState(unparkingState, thread);
  }

  /** Adds the refusal to the profiler's {@code cpa_unpark_states_refused} counter. */
  private static void reportRefusedState() {
    try {
      ProfilingContextIntegration profiling = AgentTracer.get().getProfilingContext();
      if (profiling != null) {
        profiling.unparkStateRefused();
      }
    } catch (Throwable ignored) {
      // runs inside application code: a profiler failure must not reach it
    }
  }

  /** Unparks whose target got no state because {@code MAX_UNPARKING_STATES} were held. */
  public static long refusedUnparkStates() {
    return REFUSED_STATES.get();
  }

  private static int slotOf(Thread thread) {
    return (int) thread.getId() & (TRACED_PARK_SLOTS - 1);
  }

  /**
   * Starts the CPA wait of a park: the sampled task the calling thread runs, or {@code null} when
   * it runs none or the profiler takes no traced waits. Independent of {@link #parkEnter()}, which
   * only covers threads outside a trace context.
   */
  public static TracedWaits.Wait tracedParkEnter() {
    return tracedParkEnter(TracedWaits.NO_TIMEOUT);
  }

  /** Like {@link #tracedParkEnter()} for {@code parkNanos}, which times out after {@code nanos}. */
  public static TracedWaits.Wait tracedParkEnter(long nanos) {
    TracedWaits.Wait wait = TracedWaits.enter(nanos);
    if (wait != null) {
      beginTracedPark(unparkingStates(), Thread.currentThread());
    }
    return wait;
  }

  /** Like {@link #tracedParkEnter()} for {@code parkUntil}, which times out at {@code deadline}. */
  public static TracedWaits.Wait tracedParkEnterUntil(long deadline) {
    return tracedParkEnterUntil(deadline, MILLIS);
  }

  static TracedWaits.Wait tracedParkEnterUntil(long deadline, LongSupplier millisClock) {
    // a thread that may run no sampled task takes no clock read
    return LogicalTasks.mayRunSampledTask()
        ? tracedParkEnter(untilTimeoutNanos(deadline, millisClock.getAsLong()))
        : null;
  }

  /** The nanoseconds from {@code nowMillis} to the {@code deadline} of a parkUntil, at least 1. */
  static long untilTimeoutNanos(long deadline, long nowMillis) {
    long millis = deadline - nowMillis;
    if (millis <= 0) {
      return 1L;
    }
    // saturates, so a far deadline cannot overflow the product
    return millis >= Long.MAX_VALUE / 1_000_000L ? Long.MAX_VALUE : millis * 1_000_000L;
  }

  static void beginTracedPark(WeakMap<Thread, UnparkState> unparkingState, Thread thread) {
    // counted first: an unparker that sees WAITING below also passes the slot gate
    TRACED_PARKS.incrementAndGet(slotOf(thread));
    if (unparkingState == null) {
      return;
    }
    UnparkState state = getUnparkState(unparkingState, thread);
    if (state == null) {
      state = newUnparkState(unparkingState, thread);
    }
    if (state != null) {
      // replaces an unparker of an earlier park, which did not end this one
      UNBLOCKER.set(state, WAITING);
    }
  }

  /**
   * Ends the CPA wait of a park: drains the sampled task that unparked the calling thread and
   * reports the wait. A virtual thread unmounts inside the park, so the wait is timed on the
   * thread, not on a carrier.
   */
  public static void tracedParkExit(TracedWaits.Wait wait, long blockerHash) {
    tracedParkExit(AgentTracer.get().getProfilingContext(), wait, blockerHash, unparkingStates());
  }

  static void tracedParkExit(
      ProfilingContextIntegration profiling,
      TracedWaits.Wait wait,
      long blockerHash,
      WeakMap<Thread, UnparkState> unparkingState) {
    tracedParkExit(profiling, wait, blockerHash, unparkingState, NANOS);
  }

  static void tracedParkExit(
      ProfilingContextIntegration profiling,
      TracedWaits.Wait wait,
      long blockerHash,
      WeakMap<Thread, UnparkState> unparkingState,
      LongSupplier nanoClock) {
    if (wait == null) {
      return; // an untraced park takes no clock read
    }
    tracedParkExit(profiling, wait, blockerHash, unparkingState, nanoClock.getAsLong());
  }

  static void tracedParkExit(
      ProfilingContextIntegration profiling,
      TracedWaits.Wait wait,
      long blockerHash,
      WeakMap<Thread, UnparkState> unparkingState,
      long endNanos) {
    // endNanos was read before this drain, so an unpark stamped after it cannot have ended the park
    // drained even for a park too short to report: the next park must not inherit it
    TracedWaits.Unblocker unblocker = endTracedPark(unparkingState, Thread.currentThread());
    TracedWaits.exit(
        profiling,
        wait,
        ProfilingContextIntegration.TRACED_WAIT_PARK,
        blockerHash,
        unblocker,
        endNanos);
  }

  /**
   * Returns the first unparker of the park: {@code null} when no unpark ended it (a timeout, an
   * interrupt), {@link #UNTRACED} when a thread running no sampled task did.
   */
  static TracedWaits.Unblocker endTracedPark(
      WeakMap<Thread, UnparkState> unparkingState, Thread thread) {
    TRACED_PARKS.decrementAndGet(slotOf(thread));
    UnparkState state = getUnparkState(unparkingState, thread);
    if (state == null) {
      return null;
    }
    TracedWaits.Unblocker unblocker = UNBLOCKER.getAndSet(state, null);
    if (ThreadSupport.isVirtual(thread)) {
      // only traced parks use a virtual thread's state, so it ends with the park
      unparkingState.remove(thread);
    }
    return unblocker == WAITING ? null : unblocker;
  }
}
