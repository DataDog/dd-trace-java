// Copyright 2026 Datadog, Inc.
package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.environment.ThreadSupport;
import datadog.trace.bootstrap.WeakMap;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.ProfilerContext;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LockSupportHelperTest {
  private interface ProfilerSpanContext extends AgentSpanContext, ProfilerContext {}

  private AgentTracer.TracerAPI previousTracer;
  private final Set<Thread> targetThreads = new HashSet<>();

  @BeforeAll
  static void registerWeakMapSupplier() {
    WeakMap.Supplier.registerIfAbsent(
        new WeakMap.Supplier() {
          @Override
          protected <K, V> WeakMap<K, V> get() {
            return new TestWeakMap<>();
          }
        });
  }

  @BeforeEach
  void setUp() {
    previousTracer = AgentTracer.get();
    AgentTracer.forceRegister(tracerWithActiveSpan(null));
    LockSupportHelper.UNPARKING_STATE.remove(Thread.currentThread());
  }

  @AfterEach
  void tearDown() {
    LockSupportHelper.UNPARKING_STATE.remove(Thread.currentThread());
    for (Thread target : targetThreads) {
      LockSupportHelper.UNPARKING_STATE.remove(target);
    }
    targetThreads.clear();
    AgentTracer.forceRegister(previousTracer);
  }

  @Test
  void tracedParkExitDrainsTheSampledUnparkerAndReportsThePark() {
    Thread current = Thread.currentThread();
    LockSupportHelper.UnparkState state = new LockSupportHelper.UnparkState();
    state.unblocker = new TracedWaits.Unblocker(9L, 77L, 2);
    LockSupportHelper.UNPARKING_STATE.put(current, state);
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);
    TracedWaits.Wait wait =
        new TracedWaits.Wait(3, 77L, System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(50));

    LockSupportHelper.tracedParkExit(profiling, wait, 19L, LockSupportHelper.UNPARKING_STATE);

    verify(profiling)
        .recordTracedTaskBlock(
            org.mockito.ArgumentMatchers.eq(ProfilingContextIntegration.TRACED_WAIT_PARK),
            org.mockito.ArgumentMatchers.anyLong(),
            org.mockito.ArgumentMatchers.eq(19L),
            org.mockito.ArgumentMatchers.eq(9L),
            org.mockito.ArgumentMatchers.eq(3),
            org.mockito.ArgumentMatchers.eq(2));
    assertNull(state.unblocker, "the next park must not see this unparker again");
  }

  @Test
  void tracedParkExitWithoutAnUnparkerLinksNoTask() {
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);
    TracedWaits.Wait wait =
        new TracedWaits.Wait(3, 77L, System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(50));

    LockSupportHelper.tracedParkExit(profiling, wait, 0L, LockSupportHelper.UNPARKING_STATE);

    verify(profiling)
        .recordTracedTaskBlock(
            org.mockito.ArgumentMatchers.eq(ProfilingContextIntegration.TRACED_WAIT_PARK),
            org.mockito.ArgumentMatchers.anyLong(),
            org.mockito.ArgumentMatchers.eq(0L),
            org.mockito.ArgumentMatchers.eq(0L),
            org.mockito.ArgumentMatchers.eq(3),
            org.mockito.ArgumentMatchers.eq(0));
  }

  @Test
  void nullIntegrationDoesNotAcceptEntry() {
    assertNull(LockSupportHelper.parkEnter(null));
  }

  @Test
  void rejectedEntryDoesNotRequireExit() {
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);
    when(profiling.parkEnter()).thenReturn(false);

    ProfilingContextIntegration accepted = LockSupportHelper.parkEnter(profiling);
    LockSupportHelper.parkExit(accepted, 0L, 17L);

    assertNull(accepted);
    verify(profiling).parkEnter();
    verify(profiling, never()).parkExit(0L, 17L);
  }

  @Test
  void acceptedEntryIsAlwaysPairedWithExit() {
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);
    when(profiling.parkEnter()).thenReturn(true);
    ProfilingContextIntegration accepted = LockSupportHelper.parkEnter(profiling);
    LockSupportHelper.parkExit(accepted, 19L, 23L);

    assertSame(profiling, accepted);
    verify(profiling).parkEnter();
    verify(profiling).parkExit(19L, 23L);
  }

  @Test
  void nullBlockerUsesZeroIdentity() {
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);
    when(profiling.parkEnter()).thenReturn(true);

    LockSupportHelper.parkExit(LockSupportHelper.parkEnter(profiling), 0L, 0L);

    verify(profiling).parkExit(0L, 0L);
  }

  @Test
  void entryAndExitFailuresDoNotEscapeInstrumentation() {
    ProfilingContextIntegration entryFailure = mock(ProfilingContextIntegration.class);
    doThrow(new IllegalStateException("enter")).when(entryFailure).parkEnter();
    assertNull(LockSupportHelper.parkEnter(entryFailure));

    ProfilingContextIntegration exitFailure = mock(ProfilingContextIntegration.class);
    when(exitFailure.parkEnter()).thenReturn(true);
    doThrow(new IllegalStateException("exit")).when(exitFailure).parkExit(0L, 0L);
    ProfilingContextIntegration accepted = LockSupportHelper.parkEnter(exitFailure);

    assertDoesNotThrow(() -> LockSupportHelper.parkExit(accepted, 0L, 0L));
  }

  @Test
  void acceptedExitDrainsUnparkAttribution() {
    Thread current = Thread.currentThread();
    LockSupportHelper.UnparkState state = new LockSupportHelper.UnparkState();
    state.unblockingSpanId = 31L;
    LockSupportHelper.UNPARKING_STATE.put(current, state);
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);

    LockSupportHelper.parkExit(profiling, 0L);

    assertEquals(0L, unblockingSpanId(current));
    verify(profiling).parkExit(0L, 31L);
  }

  @Test
  void rejectedNestedExitDoesNotDrainOwnerAttribution() {
    Thread current = Thread.currentThread();
    LockSupportHelper.UnparkState state = new LockSupportHelper.UnparkState();
    state.unblockingSpanId = 32L;
    LockSupportHelper.UNPARKING_STATE.put(current, state);

    LockSupportHelper.parkExit(null, 0L);

    assertEquals(32L, unblockingSpanId(current));
  }

  @Test
  void latestTracedUnparkWins() {
    Thread target = newTargetThread();
    installActiveSpan(41L);
    LockSupportHelper.recordUnpark(target);
    installActiveSpan(42L);

    LockSupportHelper.recordUnpark(target);

    assertEquals(42L, unblockingSpanId(target));
  }

  @Test
  void laterUntracedUnparkClearsOlderTracedCaller() {
    Thread target = newTargetThread();
    installActiveSpan(51L);
    LockSupportHelper.recordUnpark(target);
    AgentTracer.forceRegister(tracerWithActiveSpan(null));

    LockSupportHelper.recordUnpark(target);

    assertEquals(0L, unblockingSpanId(target));
  }

  @Test
  void nonProfilerSpanContextClearsOlderTracedCaller() {
    Thread target = newTargetThread();
    installActiveSpan(61L);
    LockSupportHelper.recordUnpark(target);
    AgentSpan span = mock(AgentSpan.class);
    when(span.spanContext()).thenReturn(mock(AgentSpanContext.class));
    AgentTracer.forceRegister(tracerWithActiveSpan(span));

    LockSupportHelper.recordUnpark(target);

    assertEquals(0L, unblockingSpanId(target));
  }

  @Test
  void nullUnparkTargetIsNoOp() {
    installActiveSpan(71L);
    // UNPARKING_STATE is shared for the whole JVM, so only the delta is meaningful.
    int sizeBefore = LockSupportHelper.UNPARKING_STATE.size();

    LockSupportHelper.recordUnpark(null);

    assertEquals(sizeBefore, LockSupportHelper.UNPARKING_STATE.size());
  }

  @Test
  void unparkAttributionIsSkippedWhenProfilerDoesNotConsumeIt() {
    Thread target = newTargetThread();
    AgentSpan span = mock(AgentSpan.class);
    ProfilerSpanContext context = mock(ProfilerSpanContext.class);
    when(span.spanContext()).thenReturn(context);
    when(context.getSpanId()).thenReturn(81L);
    AgentTracer.forceRegister(tracerWithActiveSpan(span, false));

    LockSupportHelper.recordUnpark(target);

    assertNull(LockSupportHelper.UNPARKING_STATE.get(target));
    verify(span, never()).spanContext();
  }

  @Test
  void tracedUnparkIsDrainedByTheParkExitOfTheTargetThread() throws Exception {
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);
    // The park advice drains the state from the parked thread itself, not from the unparker.
    Thread target = new Thread(() -> LockSupportHelper.parkExit(profiling, 7L));
    targetThreads.add(target);
    installActiveSpan(91L);

    LockSupportHelper.recordUnpark(target);
    assertEquals(91L, unblockingSpanId(target));

    target.start();
    target.join(TimeUnit.SECONDS.toMillis(10));

    assertFalse(target.isAlive(), "Target thread did not finish");
    assertEquals(0L, unblockingSpanId(target));
    verify(profiling).parkExit(7L, 91L);
  }

  @Test
  void virtualThreadTargetsAreNotTracked() throws Exception {
    Optional<ExecutorService> maybeExecutor = ThreadSupport.newVirtualThreadPerTaskExecutor();
    assumeTrue(maybeExecutor.isPresent(), "Virtual threads are unavailable");
    ExecutorService executor = maybeExecutor.get();
    installActiveSpan(101L);
    int sizeBefore = LockSupportHelper.UNPARKING_STATE.size();
    try {
      CompletableFuture<Thread> virtual = new CompletableFuture<>();
      executor.execute(() -> virtual.complete(Thread.currentThread()));
      // ddprof never owns virtual-thread park intervals, so nothing would ever drain the state.
      LockSupportHelper.recordUnpark(virtual.get(10, TimeUnit.SECONDS));

      assertEquals(sizeBefore, LockSupportHelper.UNPARKING_STATE.size());
    } finally {
      executor.shutdown();
    }
  }

  @Test
  void tracedParkStartDropsTheUnparkerOfAnEarlierPark() {
    Thread current = Thread.currentThread();
    LockSupportHelper.UnparkState state = new LockSupportHelper.UnparkState();
    // e.g. the root that woke an idle pool worker whose own park was untraced
    state.unblocker = new TracedWaits.Unblocker(9L, 77L, 2);
    LockSupportHelper.UNPARKING_STATE.put(current, state);

    LockSupportHelper.beginTracedPark(LockSupportHelper.UNPARKING_STATE, current);

    assertNull(LockSupportHelper.endTracedPark(LockSupportHelper.UNPARKING_STATE, current));
  }

  @Test
  void untracedUnparkEndsATracedParkWithNoUnblocker() {
    Thread target = newTargetThread();
    LockSupportHelper.beginTracedPark(LockSupportHelper.UNPARKING_STATE, target);
    // the default config: owned producers off, so unpark attribution is not consumed
    AgentTracer.forceRegister(tracerWithActiveSpan(null, false));
    try {
      LockSupportHelper.recordUnpark(target);

      assertSame(
          LockSupportHelper.UNTRACED, LockSupportHelper.UNPARKING_STATE.get(target).unblocker);
    } finally {
      LockSupportHelper.endTracedPark(LockSupportHelper.UNPARKING_STATE, target);
    }
  }

  @Test
  void anUntracedUnparkIsReportedWhereNoUnparkIsNot() {
    Thread target = newTargetThread();
    AgentTracer.forceRegister(tracerWithActiveSpan(null, false));

    LockSupportHelper.beginTracedPark(LockSupportHelper.UNPARKING_STATE, target);
    LockSupportHelper.recordUnpark(target);
    assertSame(
        LockSupportHelper.UNTRACED,
        LockSupportHelper.endTracedPark(LockSupportHelper.UNPARKING_STATE, target));

    LockSupportHelper.beginTracedPark(LockSupportHelper.UNPARKING_STATE, target);
    assertNull(
        LockSupportHelper.endTracedPark(LockSupportHelper.UNPARKING_STATE, target),
        "a park that nothing unparked, a timeout, is not a wake from outside");
  }

  @Test
  void tracedUnparkOfAVirtualThreadOutsideATracedParkCreatesNoState() throws Exception {
    Optional<ExecutorService> maybeExecutor = ThreadSupport.newVirtualThreadPerTaskExecutor();
    assumeTrue(maybeExecutor.isPresent(), "Virtual threads are unavailable");
    ExecutorService executor = maybeExecutor.get();
    installActiveSpan(103L);
    try {
      CompletableFuture<Thread> virtual = new CompletableFuture<>();
      executor.execute(() -> virtual.complete(Thread.currentThread()));
      Thread target = virtual.get(10, TimeUnit.SECONDS);

      LockSupportHelper.recordUnpark(target, LockSupportHelper.UNPARKING_STATE, true, false);

      assertNull(LockSupportHelper.UNPARKING_STATE.get(target));
    } finally {
      executor.shutdown();
    }
  }

  @Test
  void tracedParkOfAVirtualThreadDropsItsStateWhenItEnds() throws Exception {
    Optional<ExecutorService> maybeExecutor = ThreadSupport.newVirtualThreadPerTaskExecutor();
    assumeTrue(maybeExecutor.isPresent(), "Virtual threads are unavailable");
    ExecutorService executor = maybeExecutor.get();
    try {
      CompletableFuture<boolean[]> held = new CompletableFuture<>();
      executor.execute(() -> {
        Thread current = Thread.currentThread();
        LockSupportHelper.beginTracedPark(LockSupportHelper.UNPARKING_STATE, current);
        boolean during = LockSupportHelper.UNPARKING_STATE.get(current) != null;
        LockSupportHelper.endTracedPark(LockSupportHelper.UNPARKING_STATE, current);
        boolean after = LockSupportHelper.UNPARKING_STATE.get(current) != null;
        held.complete(new boolean[] {during, after});
      });
      boolean[] state = held.get(10, TimeUnit.SECONDS);

      assertTrue(state[0], "the park holds a state for its unparker");
      assertFalse(state[1], "nothing else drains a virtual thread's state");
    } finally {
      executor.shutdown();
    }
  }

  @Test
  void stateRefusedAtTheCapIsCounted() {
    WeakMap<Thread, LockSupportHelper.UnparkState> full = new FullWeakMap<>();
    Thread target = newTargetThread();
    installActiveSpan(111L);
    long before = LockSupportHelper.refusedUnparkStates();

    LockSupportHelper.recordUnpark(target, full);
    LockSupportHelper.beginTracedPark(full, target);
    LockSupportHelper.endTracedPark(full, target);

    assertNull(full.get(target));
    assertEquals(before + 2, LockSupportHelper.refusedUnparkStates());
  }

  @Test
  void unavailableStateMapDuringRecursiveInitializationIsNoOp() {
    installActiveSpan(72L);

    assertDoesNotThrow(() -> LockSupportHelper.recordUnpark(newTargetThread(), null));
  }

  @Test
  void unavailableStateMapDuringParkExitIsNoOp() {
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);

    assertDoesNotThrow(() -> LockSupportHelper.parkExit(profiling, 0L, null));

    verify(profiling).parkExit(0L, 0L);
  }

  private Thread newTargetThread() {
    Thread thread = new Thread(() -> {});
    targetThreads.add(thread);
    return thread;
  }

  private static long unblockingSpanId(Thread thread) {
    LockSupportHelper.UnparkState state = LockSupportHelper.UNPARKING_STATE.get(thread);
    return state == null ? 0L : state.unblockingSpanId;
  }

  private static void installActiveSpan(long spanId) {
    AgentSpan span = mock(AgentSpan.class);
    ProfilerSpanContext context = mock(ProfilerSpanContext.class);
    when(span.spanContext()).thenReturn(context);
    when(context.getSpanId()).thenReturn(spanId);
    AgentTracer.forceRegister(tracerWithActiveSpan(span));
  }

  private static AgentTracer.TracerAPI tracerWithActiveSpan(AgentSpan span) {
    return tracerWithActiveSpan(span, true);
  }

  private static AgentTracer.TracerAPI tracerWithActiveSpan(
      AgentSpan span, boolean unparkAttributionEnabled) {
    AgentTracer.TracerAPI tracer = mock(AgentTracer.TracerAPI.class);
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);
    when(profiling.isUnparkAttributionEnabled()).thenReturn(unparkAttributionEnabled);
    when(tracer.getProfilingContext()).thenReturn(profiling);
    when(tracer.activeSpan()).thenReturn(span);
    return tracer;
  }

  /** Reports {@code MAX_UNPARKING_STATES} entries, so no state is added. */
  private static final class FullWeakMap<K, V> extends TestWeakMap<K, V> {
    @Override
    public int size() {
      return LockSupportHelper.MAX_UNPARKING_STATES;
    }
  }

  private static class TestWeakMap<K, V> implements WeakMap<K, V> {
    private final ConcurrentMap<K, V> delegate = new ConcurrentHashMap<>();

    @Override
    public int size() {
      return delegate.size();
    }

    @Override
    public boolean containsKey(K target) {
      return delegate.containsKey(target);
    }

    @Override
    public V get(K key) {
      return delegate.get(key);
    }

    @Override
    public void put(K key, V value) {
      delegate.put(key, value);
    }

    @Override
    public void putIfAbsent(K key, V value) {
      delegate.putIfAbsent(key, value);
    }

    @Override
    public V computeIfAbsent(K key, Function<? super K, ? extends V> supplier) {
      return delegate.computeIfAbsent(key, supplier);
    }

    @Override
    public V remove(K key) {
      return delegate.remove(key);
    }
  }
}
