package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.ContextStore;
import java.lang.reflect.Field;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ConcurrentStateTest {
  private static final int ITERATIONS = 10_000;
  private static final long BARRIER_TIMEOUT_SECONDS = 10;
  private static final Object KEY = new Object();

  /** The ways a thread can end the use of a continuation that other threads are also ending. */
  enum Ending {
    CANCEL_AND_CLEAR {
      @Override
      void end(ContextStore<Object, ConcurrentState> store) {
        ConcurrentState.cancelAndClearContinuation(store, KEY);
      }
    },
    CLOSE_SCOPE_AFTER_THROW {
      @Override
      void end(ContextStore<Object, ConcurrentState> store) {
        ConcurrentState.closeScope(store, KEY, null, new RuntimeException("thrown on entry"));
      }
    };

    abstract void end(ContextStore<Object, ConcurrentState> store);
  }

  /**
   * Two threads read the same continuation before either clears it, as when two threads fire the
   * same {@code CompletableFuture} relay. Exactly one of them may release it.
   */
  @ParameterizedTest
  @EnumSource(Ending.class)
  @Timeout(60)
  void onlyOneRacingThreadReleasesContinuation(Ending ending) throws Exception {
    ConcurrentState state = ConcurrentState.FACTORY.create();
    ContextStore<Object, ConcurrentState> store = new SingleStateStore(state);
    CountingContinuation continuation = new CountingContinuation();
    CyclicBarrier barrier = new CyclicBarrier(3);
    AtomicReference<Throwable> raceFailure = new AtomicReference<>();
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      executor.execute(() -> race(store, barrier, ending, raceFailure));
      executor.execute(() -> race(store, barrier, ending, raceFailure));
      for (int i = 0; i < ITERATIONS; i++) {
        setContinuation(state, continuation);
        awaitRacers(barrier, raceFailure);
        awaitRacers(barrier, raceFailure);
        assertEquals(1, continuation.releases.getAndSet(0), "iteration " + i);
        // the winner cleared the state, so a late activation finds nothing to resume
        assertNull(ConcurrentState.activateAndContinueContinuation(store, KEY));
        assertEquals(0, continuation.resumes.get(), "iteration " + i);
      }
    } finally {
      executor.shutdownNow();
    }
  }

  /** Runs the racing thread's iterations; on failure records it and breaks the barrier. */
  private static void race(
      ContextStore<Object, ConcurrentState> store,
      CyclicBarrier barrier,
      Ending ending,
      AtomicReference<Throwable> raceFailure) {
    try {
      for (int i = 0; i < ITERATIONS; i++) {
        barrier.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        ending.end(store);
        barrier.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      }
    } catch (Throwable t) {
      raceFailure.compareAndSet(null, t);
      barrier.reset();
    }
  }

  /** Waits for both racing threads, reporting the first racing thread's error if one failed. */
  private static void awaitRacers(CyclicBarrier barrier, AtomicReference<Throwable> raceFailure)
      throws Exception {
    try {
      barrier.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (BrokenBarrierException e) {
      Throwable failure = raceFailure.get();
      if (failure != null) {
        throw new AssertionError("a racing thread failed", failure);
      }
      throw e;
    }
  }

  /** There is no public way to install a counting continuation in a {@link ConcurrentState}. */
  private static void setContinuation(ConcurrentState state, ContextContinuation continuation)
      throws ReflectiveOperationException {
    Field field = ConcurrentState.class.getDeclaredField("continuation");
    field.setAccessible(true);
    field.set(state, continuation);
  }

  private static final class SingleStateStore implements ContextStore<Object, ConcurrentState> {
    private final ConcurrentState state;

    SingleStateStore(ConcurrentState state) {
      this.state = state;
    }

    @Override
    public ConcurrentState get(Object key) {
      return state;
    }

    @Override
    public void put(Object key, ConcurrentState context) {
      throw new UnsupportedOperationException();
    }

    @Override
    public ConcurrentState getOrPut(Object key, ConcurrentState context) {
      throw new UnsupportedOperationException();
    }

    @Override
    public ConcurrentState getOrCompute(
        Object key, Function<? super Object, ConcurrentState> contextFactory) {
      throw new UnsupportedOperationException();
    }

    @Override
    public ConcurrentState remove(Object key) {
      throw new UnsupportedOperationException();
    }
  }

  private static final class CountingContinuation implements ContextContinuation {
    final AtomicInteger resumes = new AtomicInteger();
    final AtomicInteger releases = new AtomicInteger();

    @Override
    public ContextContinuation hold() {
      return this;
    }

    @Override
    public Context context() {
      return Context.root();
    }

    @Override
    public ContextScope resume() {
      resumes.incrementAndGet();
      return context().attach();
    }

    @Override
    public void release() {
      releases.incrementAndGet();
    }
  }
}
