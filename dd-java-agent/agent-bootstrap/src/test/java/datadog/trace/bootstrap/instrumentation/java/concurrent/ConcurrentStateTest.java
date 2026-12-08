package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.ContextStore;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class ConcurrentStateTest {
  private static final int ITERATIONS = 50_000;
  private static final Object KEY = new Object();

  @Test
  void cancelDuringCaptureReleasesContinuationOnce() {
    ConcurrentState[] holder = new ConcurrentState[1];
    ContextStore<Object, ConcurrentState> store = storeFor(holder);
    CountingContinuation continuation = new CountingContinuation();
    // capture() runs after the state is claimed and before the continuation is stored
    Context context =
        new TestContext(() -> {
          ConcurrentState.cancelAndClearContinuation(store, KEY);
          return continuation;
        });

    ConcurrentState.captureContinuation(store, KEY, context);

    assertEquals(1, continuation.releases.get());
    assertEquals(0, continuation.resumes.get());
    assertNull(ConcurrentState.activateAndContinueContinuation(store, KEY));
    ConcurrentState.cancelAndClearContinuation(store, KEY);
    assertEquals(1, continuation.releases.get());

    // a cancelled state is never reused
    CountingContinuation later = new CountingContinuation();
    ConcurrentState.captureContinuation(store, KEY, new TestContext(() -> later));
    assertEquals(0, later.releases.get() + later.resumes.get());
    assertNull(ConcurrentState.activateAndContinueContinuation(store, KEY));
  }

  @Test
  @Timeout(60)
  void racingCaptureAndCancelReleaseContinuationOnce() throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(2);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      CountingContinuation[] continuation = new CountingContinuation[1];
      ConcurrentState[] holder = new ConcurrentState[1];
      ContextStore<Object, ConcurrentState> store = storeFor(holder);
      Future<?> canceller =
          executor.submit(() -> {
            try {
              for (int i = 0; i < ITERATIONS; i++) {
                barrier.await();
                ConcurrentState.cancelAndClearContinuation(store, KEY);
                barrier.await();
              }
            } catch (Exception e) {
              throw new AssertionError(e);
            }
          });
      for (int i = 0; i < ITERATIONS; i++) {
        holder[0] = newState();
        continuation[0] = new CountingContinuation();
        Context context = new TestContext(() -> continuation[0]);
        barrier.await();
        ConcurrentState.captureContinuation(store, KEY, context);
        barrier.await();
        // a continuation is never lost: it is released once, or cancel ran first and it is still
        // stored for the task to resume
        ContextScope scope = ConcurrentState.activateAndContinueContinuation(store, KEY);
        if (scope == null) {
          assertEquals(1, continuation[0].releases.get(), "iteration " + i);
        } else {
          scope.close();
          assertEquals(0, continuation[0].releases.get(), "iteration " + i);
        }
      }
      canceller.get();
    } finally {
      executor.shutdownNow();
    }
  }

  private static ConcurrentState newState() {
    return ConcurrentState.FACTORY.create();
  }

  @SuppressWarnings("unchecked")
  private static ContextStore<Object, ConcurrentState> storeFor(ConcurrentState[] holder) {
    holder[0] = newState();
    ContextStore<Object, ConcurrentState> store = mock(ContextStore.class);
    when(store.get(KEY)).thenAnswer(invocation -> holder[0]);
    when(store.getOrCreate(eq(KEY), any())).thenAnswer(invocation -> holder[0]);
    return store;
  }

  private static class TestContext implements Context {
    private final java.util.function.Supplier<ContextContinuation> capture;

    TestContext(java.util.function.Supplier<ContextContinuation> capture) {
      this.capture = capture;
    }

    @Override
    public ContextContinuation capture() {
      return capture.get();
    }

    @Override
    public <T> T get(ContextKey<T> key) {
      return null;
    }

    @Override
    public <T> Context with(ContextKey<T> key, T value) {
      throw new UnsupportedOperationException();
    }
  }

  private static class CountingContinuation implements ContextContinuation {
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
