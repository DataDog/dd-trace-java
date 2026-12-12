package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.trace.bootstrap.ContextStore;
import org.junit.jupiter.api.Test;

class ConcurrentStateTest {

  @Test
  void exceptionalCleanupClaimsReleaseBeforeCompletionCleanup() {
    @SuppressWarnings("unchecked")
    ContextStore<Object, ConcurrentState> store = mock(ContextStore.class);
    Object task = new Object();
    ConcurrentState state = ConcurrentState.FACTORY.create();
    when(store.getOrCreate(task, ConcurrentState.FACTORY)).thenReturn(state);
    when(store.get(task)).thenReturn(state);

    Context context = mock(Context.class);
    ContextContinuation continuation = mock(ContextContinuation.class);
    when(context.capture()).thenReturn(continuation);
    when(continuation.hold()).thenReturn(continuation);
    ConcurrentState.captureContinuation(store, task, context);

    ConcurrentState.closeScope(store, task, null, new IllegalStateException());
    verify(continuation).release();

    ConcurrentState.cancelAndClearContinuation(store, task);
    verify(continuation).release();
  }
}
