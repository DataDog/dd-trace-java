package datadog.trace.instrumentation.okhttp3;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import datadog.appsec.api.blocking.BlockingException;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Covers the single-completion contract of {@link AppSecBlockingCallback}. */
class AppSecBlockingCallbackTest {

  private Call call;
  private Callback delegate;
  private AppSecBlockingCallback callback;

  @BeforeEach
  void setUp() {
    call = mock(Call.class);
    delegate = mock(Callback.class);
    callback = new AppSecBlockingCallback(call, delegate);
  }

  @Test
  void onResponseDelegates() throws IOException {
    Response response = response();

    callback.onResponse(call, response);

    verify(delegate).onResponse(call, response);
  }

  @Test
  void onFailureDelegates() {
    IOException failure = new IOException("boom");

    callback.onFailure(call, failure);

    verify(delegate).onFailure(call, failure);
  }

  @Test
  void onBlockedWithoutPriorCallbackCallsOnFailureOnce() {
    BlockingException blocking = new BlockingException("blocked");

    callback.onBlocked(blocking);

    ArgumentCaptor<IOException> captor = ArgumentCaptor.forClass(IOException.class);
    verify(delegate, times(1)).onFailure(eq(call), captor.capture());
    assertSame(blocking, captor.getValue().getCause());
  }

  @Test
  void onBlockedAfterOnResponseDoesNotCallOnFailure() throws IOException {
    callback.onResponse(call, response());

    callback.onBlocked(new BlockingException("blocked"));

    verify(delegate, never()).onFailure(any(), any());
  }

  @Test
  void onBlockedAfterOnFailureDoesNotCallOnFailureAgain() {
    IOException failure = new IOException("canceled");
    callback.onFailure(call, failure);

    callback.onBlocked(new BlockingException("blocked"));

    verify(delegate, times(1)).onFailure(any(), any());
    verify(delegate).onFailure(call, failure);
  }

  @Test
  void onBlockedTwiceCallsOnFailureOnce() {
    callback.onBlocked(new BlockingException("blocked"));
    callback.onBlocked(new BlockingException("blocked again"));

    verify(delegate, times(1)).onFailure(any(), any());
  }

  @Test
  void onClearedDoesNotSignalTheDelegate() {
    callback.onCleared(new BlockingException("blocked"));

    verifyNoInteractions(delegate);
  }

  @Test
  void throwingOnResponseStillMarksSignalled() throws IOException {
    Response response = response();
    BlockingException fromUser = new BlockingException("user code");
    doThrow(fromUser).when(delegate).onResponse(call, response);

    assertThrows(BlockingException.class, () -> callback.onResponse(call, response));
    callback.onBlocked(fromUser);

    verify(delegate, never()).onFailure(any(), any());
  }

  @Test
  void isNotRunningInsideEnqueueBeforeEnterEnqueue() {
    assertFalse(callback.isRunningInsideEnqueue());
  }

  @Test
  void isRunningInsideEnqueueOnTheEnqueueThread() {
    callback.enterEnqueue();

    assertTrue(callback.isRunningInsideEnqueue());
  }

  @Test
  void isNotRunningInsideEnqueueOnAnotherThread() throws InterruptedException {
    callback.enterEnqueue();
    AtomicBoolean result = new AtomicBoolean(true);
    Thread other = new Thread(() -> result.set(callback.isRunningInsideEnqueue()));
    other.start();
    other.join();

    assertFalse(result.get());
  }

  @Test
  void isNotRunningInsideEnqueueOnTheEnqueueThreadAfterExitEnqueue() {
    callback.enterEnqueue();
    callback.exitEnqueue();

    assertFalse(callback.isRunningInsideEnqueue());
  }

  private static Response response() {
    return new Response.Builder()
        .request(new Request.Builder().url("http://example.com/").build())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .build();
  }
}
