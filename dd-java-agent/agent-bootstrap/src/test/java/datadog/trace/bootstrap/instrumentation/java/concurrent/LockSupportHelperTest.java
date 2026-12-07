// Copyright 2026 Datadog, Inc.
package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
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
    LockSupportHelper.unparkingStates().remove(Thread.currentThread());
  }

  @AfterEach
  void tearDown() {
    LockSupportHelper.unparkingStates().remove(Thread.currentThread());
    for (Thread target : targetThreads) {
      LockSupportHelper.unparkingStates().remove(target);
    }
    targetThreads.clear();
    AgentTracer.forceRegister(previousTracer);
  }

  @Test
  void tracedParkExitDrainsTheSampledUnparkerAndReportsThePark() {
    Thread current = Thread.currentThread();
    LockSupportHelper.UnparkState state = new LockSupportHelper.UnparkState();
    state.unblocker = new TracedWaits.Unblocker(9L, 77L, 2);
    LockSupportHelper.unparkingStates().put(current, state);
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);
    TracedWaits.Wait wait =
        new TracedWaits.Wait(3, 77L, System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(50));

    LockSupportHelper.tracedParkExit(profiling, wait, 19L, LockSupportHelper.unparkingStates());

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

    LockSupportHelper.tracedParkExit(profiling, wait, 0L, LockSupportHelper.unparkingStates());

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
    LockSupportHelper.unparkingStates().put(current, state);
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
    LockSupportHelper.unparkingStates().put(current, state);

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
    // the unparking state map is shared for the whole JVM, so only the delta is meaningful.
    int sizeBefore = LockSupportHelper.unparkingStates().size();

    LockSupportHelper.recordUnpark(null);

    assertEquals(sizeBefore, LockSupportHelper.unparkingStates().size());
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

    assertNull(LockSupportHelper.unparkingStates().get(target));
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
    int sizeBefore = LockSupportHelper.unparkingStates().size();
    try {
      CompletableFuture<Thread> virtual = new CompletableFuture<>();
      executor.execute(() -> virtual.complete(Thread.currentThread()));
      // ddprof never owns virtual-thread park intervals, so nothing would ever drain the state.
      LockSupportHelper.recordUnpark(virtual.get(10, TimeUnit.SECONDS));

      assertEquals(sizeBefore, LockSupportHelper.unparkingStates().size());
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
    LockSupportHelper.unparkingStates().put(current, state);

    LockSupportHelper.beginTracedPark(LockSupportHelper.unparkingStates(), current);

    assertNull(LockSupportHelper.endTracedPark(LockSupportHelper.unparkingStates(), current));
  }

  @Test
  void untracedUnparkEndsATracedParkWithNoUnblocker() {
    Thread target = newTargetThread();
    LockSupportHelper.beginTracedPark(LockSupportHelper.unparkingStates(), target);
    // the default config: owned producers off, so unpark attribution is not consumed
    AgentTracer.forceRegister(tracerWithActiveSpan(null, false));
    try {
      LockSupportHelper.recordUnpark(target);

      assertSame(
          LockSupportHelper.UNTRACED, LockSupportHelper.unparkingStates().get(target).unblocker);
    } finally {
      LockSupportHelper.endTracedPark(LockSupportHelper.unparkingStates(), target);
    }
  }

  @Test
  void anUntracedUnparkIsReportedWhereNoUnparkIsNot() {
    Thread target = newTargetThread();
    AgentTracer.forceRegister(tracerWithActiveSpan(null, false));

    LockSupportHelper.beginTracedPark(LockSupportHelper.unparkingStates(), target);
    LockSupportHelper.recordUnpark(target);
    assertSame(
        LockSupportHelper.UNTRACED,
        LockSupportHelper.endTracedPark(LockSupportHelper.unparkingStates(), target));

    LockSupportHelper.beginTracedPark(LockSupportHelper.unparkingStates(), target);
    assertNull(
        LockSupportHelper.endTracedPark(LockSupportHelper.unparkingStates(), target),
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

      LockSupportHelper.recordUnpark(target, LockSupportHelper.unparkingStates(), true, false);

      assertNull(LockSupportHelper.unparkingStates().get(target));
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
        LockSupportHelper.beginTracedPark(LockSupportHelper.unparkingStates(), current);
        boolean during = LockSupportHelper.unparkingStates().get(current) != null;
        LockSupportHelper.endTracedPark(LockSupportHelper.unparkingStates(), current);
        boolean after = LockSupportHelper.unparkingStates().get(current) != null;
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
    ProfilingContextIntegration profiling = AgentTracer.get().getProfilingContext();
    long before = LockSupportHelper.refusedUnparkStates();

    LockSupportHelper.recordUnpark(target, full);
    LockSupportHelper.beginTracedPark(full, target);
    LockSupportHelper.endTracedPark(full, target);

    assertNull(full.get(target));
    assertEquals(before + 2, LockSupportHelper.refusedUnparkStates());
    verify(profiling, times(2)).unparkStateRefused();
  }

  @Test
  void aFailingRefusalReportDoesNotReachTheApplicationAndIsStillCounted() {
    WeakMap<Thread, LockSupportHelper.UnparkState> full = new FullWeakMap<>();
    installActiveSpan(112L);
    ProfilingContextIntegration profiling = AgentTracer.get().getProfilingContext();
    doThrow(new IllegalStateException("report")).when(profiling).unparkStateRefused();
    long before = LockSupportHelper.refusedUnparkStates();

    assertDoesNotThrow(() -> LockSupportHelper.recordUnpark(newTargetThread(), full));

    assertEquals(before + 1, LockSupportHelper.refusedUnparkStates());
  }

  @Test
  void aStateThatWasGrantedIsNotReportedAsRefused() {
    Thread target = newTargetThread();
    installActiveSpan(113L);
    ProfilingContextIntegration profiling = AgentTracer.get().getProfilingContext();

    LockSupportHelper.recordUnpark(target, LockSupportHelper.unparkingStates());

    verify(profiling, never()).unparkStateRefused();
  }

  @Test
  void anUnparkStampedAfterTheParkEndedLinksNothingAndStillDrainsTheState() {
    Thread current = Thread.currentThread();
    LockSupportHelper.UnparkState state = new LockSupportHelper.UnparkState();
    long end = System.nanoTime();
    state.unblocker = new TracedWaits.Unblocker(9L, 77L, 2, end + 1);
    LockSupportHelper.unparkingStates().put(current, state);
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);
    TracedWaits.Wait wait = new TracedWaits.Wait(3, 77L, end - TimeUnit.MILLISECONDS.toNanos(50));

    LockSupportHelper.tracedParkExit(
        profiling, wait, 19L, LockSupportHelper.unparkingStates(), end);

    verify(profiling)
        .recordTracedTaskBlock(
            org.mockito.ArgumentMatchers.eq(ProfilingContextIntegration.TRACED_WAIT_PARK),
            org.mockito.ArgumentMatchers.anyLong(),
            org.mockito.ArgumentMatchers.eq(19L),
            org.mockito.ArgumentMatchers.eq(0L),
            org.mockito.ArgumentMatchers.eq(3),
            org.mockito.ArgumentMatchers.eq(0));
    assertNull(state.unblocker, "the next park must not inherit it");
  }

  @Test
  void anUnparkOfATimedParkAtItsDeadlineLinksNothing() {
    Thread current = Thread.currentThread();
    LockSupportHelper.UnparkState state = new LockSupportHelper.UnparkState();
    long start = System.nanoTime();
    long timeout = TimeUnit.MILLISECONDS.toNanos(20);
    state.unblocker = new TracedWaits.Unblocker(9L, 77L, 2, start + timeout);
    LockSupportHelper.unparkingStates().put(current, state);
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);
    TracedWaits.Wait wait = new TracedWaits.Wait(3, 77L, start, timeout);

    LockSupportHelper.tracedParkExit(
        profiling,
        wait,
        19L,
        LockSupportHelper.unparkingStates(),
        start + TimeUnit.MILLISECONDS.toNanos(30));

    verify(profiling)
        .recordTracedTaskBlock(
            org.mockito.ArgumentMatchers.eq(ProfilingContextIntegration.TRACED_WAIT_PARK),
            org.mockito.ArgumentMatchers.anyLong(),
            org.mockito.ArgumentMatchers.eq(19L),
            org.mockito.ArgumentMatchers.eq(0L),
            org.mockito.ArgumentMatchers.eq(3),
            org.mockito.ArgumentMatchers.eq(0));
  }

  @Test
  void anUntracedParkExitReadsNoClock() {
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);
    AtomicInteger reads = new AtomicInteger();

    LockSupportHelper.tracedParkExit(
        profiling,
        null,
        19L,
        LockSupportHelper.unparkingStates(),
        () -> {
          reads.incrementAndGet();
          return 0L;
        });

    assertEquals(0, reads.get(), "an unsampled thread's park exit must not read the clock");
    verify(profiling, never())
        .recordTracedTaskBlock(
            org.mockito.ArgumentMatchers.anyInt(),
            org.mockito.ArgumentMatchers.anyLong(),
            org.mockito.ArgumentMatchers.anyLong(),
            org.mockito.ArgumentMatchers.anyLong(),
            org.mockito.ArgumentMatchers.anyInt(),
            org.mockito.ArgumentMatchers.anyInt());
  }

  @Test
  void aTracedParkExitReadsTheClockOnceBeforeItDrainsTheUnparker() {
    Thread current = Thread.currentThread();
    LockSupportHelper.UnparkState state = new LockSupportHelper.UnparkState();
    state.unblocker = new TracedWaits.Unblocker(9L, 77L, 2);
    LockSupportHelper.unparkingStates().put(current, state);
    ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);
    long start = System.nanoTime();
    TracedWaits.Wait wait = new TracedWaits.Wait(3, 77L, start);
    AtomicInteger reads = new AtomicInteger();
    AtomicReference<Object> unblockerAtRead = new AtomicReference<>();

    LockSupportHelper.tracedParkExit(
        profiling,
        wait,
        19L,
        LockSupportHelper.unparkingStates(),
        () -> {
          reads.incrementAndGet();
          unblockerAtRead.set(state.unblocker);
          return start + TimeUnit.MILLISECONDS.toNanos(50);
        });

    assertEquals(1, reads.get());
    assertNotNull(unblockerAtRead.get(), "the end time is read before the unparker is drained");
    assertNull(state.unblocker);
    verify(profiling)
        .recordTracedTaskBlock(
            org.mockito.ArgumentMatchers.eq(ProfilingContextIntegration.TRACED_WAIT_PARK),
            org.mockito.ArgumentMatchers.eq(TimeUnit.MILLISECONDS.toNanos(50)),
            org.mockito.ArgumentMatchers.eq(19L),
            org.mockito.ArgumentMatchers.eq(9L),
            org.mockito.ArgumentMatchers.eq(3),
            org.mockito.ArgumentMatchers.eq(2));
  }

  @Test
  void aParkUntilOfAThreadThatMayRunNoSampledTaskReadsNoClock() {
    AtomicInteger reads = new AtomicInteger();

    TracedWaits.Wait wait =
        LockSupportHelper.tracedParkEnterUntil(
            System.currentTimeMillis() + 1_000L,
            () -> {
              reads.incrementAndGet();
              return 0L;
            });

    assertNull(wait);
    assertEquals(0, reads.get(), "an unsampled thread's parkUntil must not read the clock");
  }

  @Test
  void parkUntilTimesOutAtTheDeadlineSaturatedAndAtLeastOneNanosecond() {
    long safe = Long.MAX_VALUE / 1_000_000L;

    assertEquals(1L, LockSupportHelper.untilTimeoutNanos(1_000L, 1_000L));
    assertEquals(1L, LockSupportHelper.untilTimeoutNanos(999L, 1_000L));
    assertEquals(1_500_000_000L, LockSupportHelper.untilTimeoutNanos(2_500L, 1_000L));
    assertEquals((safe - 1) * 1_000_000L, LockSupportHelper.untilTimeoutNanos(safe - 1, 0L));
    assertEquals(Long.MAX_VALUE, LockSupportHelper.untilTimeoutNanos(safe, 0L));
    assertEquals(Long.MAX_VALUE, LockSupportHelper.untilTimeoutNanos(Long.MAX_VALUE, 1_000L));
  }

  @Test
  void aThreadThatNeverParkedIsNotWokenByATracedUnpark() {
    LockSupportHelper.UnparkState state = waitingState();
    TracedWaits.Unblocker unblocker = new TracedWaits.Unblocker(9L, 77L, 2);

    assertFalse(LockSupportHelper.wakeTracedParkIfParked(state, new Thread(() -> {}), unblocker));

    assertSame(LockSupportHelper.WAITING, state.unblocker);
  }

  @Test
  void aParkedPlatformThreadIsWokenByTheFirstTracedUnparkOnly() throws Exception {
    LockSupportHelper.UnparkState state = waitingState();
    TracedWaits.Unblocker first = new TracedWaits.Unblocker(9L, 77L, 2);
    TracedWaits.Unblocker second = new TracedWaits.Unblocker(10L, 77L, 4);
    Parker parker = new Parker();
    Thread target = parker.startPlatform();

    awaitParked(target);

    assertTrue(LockSupportHelper.wakeTracedParkIfParked(state, target, first));
    assertFalse(LockSupportHelper.wakeTracedParkIfParked(state, target, second));
    assertSame(first, state.unblocker);
    parker.finish(target);
  }

  @Test
  void aThreadInATimedParkIsWokenByATracedUnpark() throws Exception {
    LockSupportHelper.UnparkState state = waitingState();
    TracedWaits.Unblocker unblocker = new TracedWaits.Unblocker(9L, 77L, 2);
    Parker parker = new Parker(true);
    Thread target = parker.startPlatform();
    awaitParked(target);

    assertEquals(Thread.State.TIMED_WAITING, target.getState());
    assertTrue(LockSupportHelper.wakeTracedParkIfParked(state, target, unblocker));
    assertSame(unblocker, state.unblocker);
    parker.finish(target);
  }

  @Test
  void aPlatformThreadThatAlreadyLeftItsParkIsNotWokenByATracedUnpark() throws Exception {
    LockSupportHelper.UnparkState state = waitingState();
    Parker parker = new Parker();
    Thread target = parker.startPlatform();
    awaitParked(target);

    // an untraced waker, or a timeout, ended the park: the thread now runs toward the park exit
    parker.wake(target);

    assertFalse(
        LockSupportHelper.wakeTracedParkIfParked(
            state, target, new TracedWaits.Unblocker(9L, 77L, 2)));
    assertSame(LockSupportHelper.WAITING, state.unblocker);
    parker.finish(target);
  }

  @Test
  void aParkedVirtualThreadIsWokenAndOneThatAlreadyLeftItsParkIsNot() throws Exception {
    Optional<ExecutorService> maybeExecutor = ThreadSupport.newVirtualThreadPerTaskExecutor();
    assumeTrue(maybeExecutor.isPresent(), "Virtual threads are unavailable");
    ExecutorService executor = maybeExecutor.get();
    try {
      Parker parked = new Parker();
      CompletableFuture<Thread> parkedThread = new CompletableFuture<>();
      executor.execute(parked.body(parkedThread));
      Thread target = parkedThread.get(10, TimeUnit.SECONDS);
      awaitParked(target);
      LockSupportHelper.UnparkState state = waitingState();

      assertTrue(
          LockSupportHelper.wakeTracedParkIfParked(
              state, target, new TracedWaits.Unblocker(9L, 77L, 2)));
      parked.finish(target);

      Parker woken = new Parker();
      CompletableFuture<Thread> wokenThread = new CompletableFuture<>();
      executor.execute(woken.body(wokenThread));
      Thread left = wokenThread.get(10, TimeUnit.SECONDS);
      awaitParked(left);
      woken.wake(left);
      LockSupportHelper.UnparkState other = waitingState();

      assertFalse(
          LockSupportHelper.wakeTracedParkIfParked(
              other, left, new TracedWaits.Unblocker(9L, 77L, 2)));
      assertSame(LockSupportHelper.WAITING, other.unblocker);
      woken.finish(left);
    } finally {
      executor.shutdown();
    }
  }

  @Test
  void aTracedUnparkOfATargetOutsideATracedParkReadsNoUnparkState() {
    Thread target = newTargetThread();
    CountingWeakMap<Thread, LockSupportHelper.UnparkState> states = new CountingWeakMap<>();
    installActiveSpan(201L);

    LockSupportHelper.recordUnpark(target, states, true, false);

    assertEquals(0, states.gets, "no traced park to end: its state is not read");
    assertEquals(0, states.size());
  }

  @Test
  void aTracedUnparkOfATargetInATracedParkReadsItsStateAndEndsThePark() {
    Thread target = newTargetThread();
    CountingWeakMap<Thread, LockSupportHelper.UnparkState> states = new CountingWeakMap<>();
    LockSupportHelper.beginTracedPark(states, target);
    try {
      installActiveSpan(202L);
      states.gets = 0;

      LockSupportHelper.recordUnpark(target, states, true, false);

      assertTrue(states.gets > 0, "the traced park's state is read");
      // no sampled task runs on this thread, so the wake is one from outside the trace
      assertSame(LockSupportHelper.UNTRACED, states.peek(target).unblocker);
    } finally {
      LockSupportHelper.endTracedPark(states, target);
    }
  }

  @Test
  void aTracedUnparkReadsTheStateOnlyWhileTheTargetIsCountedInToATracedPark() {
    Thread target = newTargetThread();
    CountingWeakMap<Thread, LockSupportHelper.UnparkState> states = new CountingWeakMap<>();
    installActiveSpan(203L);

    LockSupportHelper.recordUnpark(target, states, true, false); // before the park starts
    assertEquals(0, states.gets, "an unpark ahead of the park is not an unparker of it");

    LockSupportHelper.beginTracedPark(states, target);
    states.gets = 0;
    LockSupportHelper.recordUnpark(target, states, true, false); // while it waits
    assertTrue(states.gets > 0);
    assertSame(LockSupportHelper.UNTRACED, states.peek(target).unblocker);

    LockSupportHelper.endTracedPark(states, target);
    states.gets = 0;
    LockSupportHelper.recordUnpark(target, states, true, false); // after the park ended
    assertEquals(0, states.gets, "an unpark after the park ended reads no state");
    assertNull(states.peek(target).unblocker, "and names no unparker of the next park");
  }

  @Test
  void aTracedUnparkOfAVirtualThreadReadsItsStateOnlyDuringItsTracedPark() throws Exception {
    Optional<ExecutorService> maybeExecutor = ThreadSupport.newVirtualThreadPerTaskExecutor();
    assumeTrue(maybeExecutor.isPresent(), "Virtual threads are unavailable");
    ExecutorService executor = maybeExecutor.get();
    CountingWeakMap<Thread, LockSupportHelper.UnparkState> states = new CountingWeakMap<>();
    installActiveSpan(205L);
    try {
      CompletableFuture<Thread> parked = new CompletableFuture<>();
      CompletableFuture<Void> release = new CompletableFuture<>();
      executor.execute(() -> {
        Thread current = Thread.currentThread();
        LockSupportHelper.beginTracedPark(states, current);
        parked.complete(current);
        release.join();
        LockSupportHelper.endTracedPark(states, current);
      });
      Thread target = parked.get(10, TimeUnit.SECONDS);
      states.gets = 0;

      LockSupportHelper.recordUnpark(target, states, true, false);

      assertTrue(states.gets > 0, "the virtual thread's traced park is read");
      assertSame(LockSupportHelper.UNTRACED, states.peek(target).unblocker);
      release.complete(null);

      CompletableFuture<Thread> idle = new CompletableFuture<>();
      executor.execute(() -> idle.complete(Thread.currentThread()));
      Thread outside = idle.get(10, TimeUnit.SECONDS);
      states.gets = 0;

      LockSupportHelper.recordUnpark(outside, states, true, false);

      assertEquals(0, states.gets, "a virtual thread outside a traced park reads no state");
    } finally {
      executor.shutdown();
    }
  }

  private static LockSupportHelper.UnparkState waitingState() {
    LockSupportHelper.UnparkState state = new LockSupportHelper.UnparkState();
    state.unblocker = LockSupportHelper.WAITING;
    return state;
  }

  /** Spins on the thread state, which the thread reaches without any timing assumption. */
  private static void awaitParked(Thread thread) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (thread.getState() != Thread.State.WAITING
        && thread.getState() != Thread.State.TIMED_WAITING) {
      if (System.nanoTime() - deadline > 0) {
        throw new AssertionError("thread never parked: " + thread.getState());
      }
      Thread.yield();
    }
  }

  /** A thread that parks until told to wake, runs on busy-waiting, and ends when released. */
  private final class Parker {
    private final boolean timed;
    private final AtomicBoolean signalled = new AtomicBoolean();
    private final AtomicBoolean woke = new AtomicBoolean();
    private final AtomicBoolean released = new AtomicBoolean();

    Parker() {
      this(false);
    }

    Parker(boolean timed) {
      this.timed = timed;
    }

    Runnable body(CompletableFuture<Thread> self) {
      return () -> {
        self.complete(Thread.currentThread());
        while (!signalled.get()) {
          if (timed) {
            LockSupport.parkNanos(TimeUnit.MINUTES.toNanos(5));
          } else {
            LockSupport.park();
          }
        }
        woke.set(true);
        while (!released.get()) {
          Thread.yield();
        }
      };
    }

    Thread startPlatform() {
      CompletableFuture<Thread> self = new CompletableFuture<>();
      Thread thread = new Thread(body(self));
      targetThreads.add(thread);
      thread.start();
      return thread;
    }

    /** Ends the park and waits until the thread runs past it. */
    void wake(Thread thread) {
      signalled.set(true);
      LockSupport.unpark(thread);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (!woke.get()) {
        if (System.nanoTime() - deadline > 0) {
          throw new AssertionError("thread never woke");
        }
        Thread.yield();
      }
    }

    void finish(Thread thread) throws InterruptedException {
      signalled.set(true);
      released.set(true);
      LockSupport.unpark(thread);
      thread.join(TimeUnit.SECONDS.toMillis(10));
    }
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
    LockSupportHelper.UnparkState state = LockSupportHelper.unparkingStates().get(thread);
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

  /** Counts the reads of a state, which the unpark skips for a target outside a traced park. */
  private static final class CountingWeakMap<K, V> extends TestWeakMap<K, V> {
    volatile int gets;

    @Override
    public V get(K key) {
      gets++;
      return super.get(key);
    }

    /** The entry of {@code key}, without counting the read. */
    V peek(K key) {
      return super.get(key);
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
