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
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/** Helper for profiling {@code LockSupport.park*} intervals from bootstrap instrumentation. */
public final class LockSupportHelper {
  private static final int MAX_UNPARKING_STATES = 50_000;

  private static final AtomicLongFieldUpdater<UnparkState> UNBLOCKING_SPAN_ID =
      AtomicLongFieldUpdater.newUpdater(UnparkState.class, "unblockingSpanId");

  /**
   * Best-effort association between a parked thread and the most recent {@code unpark} caller's
   * active span. Weak keys avoid retaining terminated threads and each target reuses a primitive
   * state holder to avoid boxing span identifiers.
   *
   * <p>Deliberately the last field to be initialized: building the map itself parks and unparks
   * threads, so the instrumented {@code LockSupport} methods can re-enter this class on the very
   * thread running {@code <clinit>}. A {@code null} read is therefore a legal observation meaning
   * "initialization still in progress", and every reader must tolerate it.
   */
  static final WeakMap<Thread, UnparkState> UNPARKING_STATE = WeakMap.Supplier.newWeakMap();

  private static final AtomicReferenceFieldUpdater<UnparkState, TracedWaits.Unblocker> UNBLOCKER =
      AtomicReferenceFieldUpdater.newUpdater(
          UnparkState.class, TracedWaits.Unblocker.class, "unblocker");

  static final class UnparkState {
    volatile long unblockingSpanId;
    // the sampled CPA task of the last unparker; read only by the CPA wait of the parked thread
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
    parkExit(profiling, blockerHash, UNPARKING_STATE);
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
   * Records the latest unpark caller for {@code thread}. An untraced call explicitly clears an
   * older traced caller so the association follows last-writer semantics.
   */
  public static void recordUnpark(Thread thread) {
    if (thread == null) {
      return;
    }
    // unpark is extremely hot: the gates below allocate nothing and skip the active span lookup
    // (which installs a scope stack thread local on every unparking thread) unless a consumer
    // exists. A sampled CPA task is one; the owned TaskBlock producers, which only take platform
    // threads, are the other.
    ProfilingContextIntegration profiling = AgentTracer.get().getProfilingContext();
    if (profiling == null) {
      return;
    }
    boolean traced = LogicalTasks.mayRunSampledTask() && profiling.isTracedTaskBlockEnabled();
    // Virtual-thread park intervals are rejected by the owned producers, so only a CPA wait drains
    // their state; it would otherwise be reclaimed by unpredictable GC of the weak key.
    if (ThreadSupport.isVirtual(thread)
        ? !traced
        : !traced && !profiling.isUnparkAttributionEnabled()) {
      return;
    }
    recordUnpark(thread, UNPARKING_STATE, traced);
  }

  static void recordUnpark(Thread thread, WeakMap<Thread, UnparkState> unparkingState) {
    recordUnpark(thread, unparkingState, false);
  }

  static void recordUnpark(
      Thread thread, WeakMap<Thread, UnparkState> unparkingState, boolean traced) {
    if (thread == null || unparkingState == null) {
      return;
    }
    AgentSpan span = AgentTracer.activeSpan();
    AgentSpanContext context = span == null ? null : span.spanContext();
    if (context instanceof ProfilerContext) {
      UnparkState state = getUnparkState(unparkingState, thread);
      if (state == null) {
        if (unparkingState.size() >= MAX_UNPARKING_STATES) {
          return;
        }
        unparkingState.putIfAbsent(thread, new UnparkState());
        state = getUnparkState(unparkingState, thread);
      }
      if (state != null) {
        long spanId = ((ProfilerContext) context).getSpanId();
        UNBLOCKING_SPAN_ID.set(state, spanId);
        // an unparker that runs no sampled task replaces an older sampled one with none
        UNBLOCKER.set(state, traced ? TracedWaits.Unblocker.ofCurrentTask(spanId) : null);
      }
    } else {
      UnparkState state = getUnparkState(unparkingState, thread);
      if (state != null) {
        UNBLOCKING_SPAN_ID.set(state, 0L);
        UNBLOCKER.set(state, null);
      }
    }
  }

  /**
   * Starts the CPA wait of a park: the sampled task the calling thread runs, or {@code null} when
   * it runs none or the profiler takes no traced waits. Independent of {@link #parkEnter()}, which
   * only covers threads outside a trace context.
   */
  public static TracedWaits.Wait tracedParkEnter() {
    return TracedWaits.enter();
  }

  /**
   * Ends the CPA wait of a park: drains the sampled task that unparked the calling thread and
   * reports the wait. A virtual thread unmounts inside the park, so the wait is timed on the
   * thread, not on a carrier.
   */
  public static void tracedParkExit(TracedWaits.Wait wait, long blockerHash) {
    tracedParkExit(AgentTracer.get().getProfilingContext(), wait, blockerHash, UNPARKING_STATE);
  }

  static void tracedParkExit(
      ProfilingContextIntegration profiling,
      TracedWaits.Wait wait,
      long blockerHash,
      WeakMap<Thread, UnparkState> unparkingState) {
    if (wait == null) {
      return;
    }
    // drained even for a park too short to report: the next park must not inherit it
    TracedWaits.Unblocker unblocker = takeUnblocker(unparkingState, Thread.currentThread());
    TracedWaits.exit(
        profiling, wait, ProfilingContextIntegration.TRACED_WAIT_PARK, blockerHash, unblocker);
  }

  static TracedWaits.Unblocker takeUnblocker(
      WeakMap<Thread, UnparkState> unparkingState, Thread thread) {
    UnparkState state = getUnparkState(unparkingState, thread);
    return state == null ? null : UNBLOCKER.getAndSet(state, null);
  }
}
