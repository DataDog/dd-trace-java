package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.returnsFirstArg;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.ContextStore;
import java.lang.reflect.Field;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ConcurrentStateTest {
  private static final int ITERATIONS = 100_000;
  private static final Throwable FAILURE = new IllegalStateException("entry failed");
  private static Field continuationField;

  private final ContextStore<ConcurrentState, ConcurrentState> contextStore =
      mock(ContextStore.class, withSettings().stubOnly().defaultAnswer(returnsFirstArg()));

  @BeforeAll
  static void findContinuationField() throws Exception {
    continuationField = ConcurrentState.class.getDeclaredField("continuation");
    continuationField.setAccessible(true);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 10})
  void cancelAndClearReleasesOnce(int cancellations) throws Exception {
    CountingContinuation continuation = new CountingContinuation();
    ConcurrentState state = stateWithContinuation(continuation);

    for (int i = 0; i < cancellations; i++) {
      ConcurrentState.cancelAndClearContinuation(contextStore, state);
    }

    assertEquals(1, continuation.releases.get());
  }

  @Test
  void exceptionalCleanupPreventsReactivationAndReleasesOnce() throws Exception {
    CountingContinuation continuation = new CountingContinuation();
    ConcurrentState state = stateWithContinuation(continuation);

    ConcurrentState.closeScope(contextStore, state, null, FAILURE);
    assertNull(ConcurrentState.activateAndContinueContinuation(contextStore, state));
    ConcurrentState.cancelAndClearContinuation(contextStore, state);
    ConcurrentState.closeScope(contextStore, state, null, FAILURE);

    assertEquals(1, continuation.releases.get());
  }

  /**
   * Stress both cleanup paths. The barrier cannot force the workers to read the same continuation.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(60)
  void onlyOneRacingThreadReleasesContinuation(boolean cancel) throws Throwable {
    runRace(new CountingContinuation(), cancel);
  }

  @Test
  @Timeout(60)
  void workerFailureReachesTheTestThread() {
    AssertionError failure = new AssertionError("release failed");
    CountingContinuation continuation =
        new CountingContinuation() {
          @Override
          public void release() {
            throw failure;
          }
        };
    assertSame(failure, assertThrows(AssertionError.class, () -> runRace(continuation, true)));
  }

  private void runRace(CountingContinuation continuation, boolean cancel) throws Throwable {
    AtomicReference<ConcurrentState> state = new AtomicReference<>();
    AtomicReference<Throwable> workerFailure = new AtomicReference<>();
    CyclicBarrier barrier = new CyclicBarrier(3);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> first = executor.submit(() -> race(state, barrier, workerFailure, false));
      Future<?> second = executor.submit(() -> race(state, barrier, workerFailure, cancel));
      for (int i = 0; i < ITERATIONS; i++) {
        state.set(stateWithContinuation(continuation));
        barrier.await();
        barrier.await();
        Throwable failure = workerFailure.get();
        if (failure != null) {
          throw failure;
        }
        assertEquals(1, continuation.releases.getAndSet(0), "iteration " + i);
      }
      first.get();
      second.get();
    } finally {
      executor.shutdownNow();
    }
  }

  private void race(
      AtomicReference<ConcurrentState> state,
      CyclicBarrier barrier,
      AtomicReference<Throwable> workerFailure,
      boolean cancel) {
    try {
      for (int i = 0; i < ITERATIONS; i++) {
        barrier.await();
        try {
          if (cancel) {
            ConcurrentState.closeScope(contextStore, state.get(), null, FAILURE);
          } else {
            ConcurrentState.cancelAndClearContinuation(contextStore, state.get());
          }
        } catch (Throwable failure) {
          // Both workers must reach the second barrier before the test can report the failure.
          workerFailure.compareAndSet(null, failure);
        }
        barrier.await();
      }
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static ConcurrentState stateWithContinuation(ContextContinuation continuation)
      throws Exception {
    ConcurrentState state = ConcurrentState.FACTORY.create();
    continuationField.set(state, continuation);
    return state;
  }

  private static class CountingContinuation implements ContextContinuation {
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
      return context().attach();
    }

    @Override
    public void release() {
      releases.incrementAndGet();
    }
  }
}
