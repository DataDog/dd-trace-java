package datadog.context;

import static datadog.context.Context.current;
import static datadog.context.Context.root;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import javax.annotation.ParametersAreNonnullByDefault;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

@ParametersAreNonnullByDefault
class ContextListenerExceptionTest extends ContextTestBase {
  @Test
  void testListenerExceptionSwallowed() {
    ContextManager.register(
        new ContextListener() {
          @Override
          public void onUpdate(Context before, Context after) {
            throw new RuntimeException("listener failure");
          }
        });
    Context context = root().with(TEST_KEY, "value");
    assertDoesNotThrow(() -> {
      try (ContextScope scope = context.attach()) {
        assertEquals(context, current());
      }
    });
  }

  @Test
  void testListenerExceptionSwallowedOnCapture() {
    ContextManager.register(
        new ContextListener() {
          @Override
          public void onCapture(Context c) {
            throw new RuntimeException("listener failure on capture");
          }
        });
    Context context = root().with(TEST_KEY, "value");
    try (ContextScope scope = context.attach()) {
      assertDoesNotThrow(() -> {
        ContextContinuation continuation = context.capture();
        assertNotNull(continuation);
        assertEquals(context, continuation.context());
        continuation.release();
      });
    }
  }

  @Test
  void testListenerExceptionSwallowedOnRelease() {
    ContextManager.register(
        new ContextListener() {
          @Override
          public void onRelease(Context c) {
            throw new RuntimeException("listener failure on release");
          }
        });
    Context context = root().with(TEST_KEY, "value");
    try (ContextScope scope = context.attach()) {
      ContextContinuation continuation = context.capture();
      assertDoesNotThrow(continuation::release);
    }
  }

  @TableTest({
    "Scenario                         | error | requestThrow",
    "exception ignored, no throw vote | false | false       ",
    "exception ignored, throw vote    | false | true        ",
    "error ignored, no throw vote     | true  | false       ",
    "error ignored, throw vote        | true  | true        "
  })
  void closeErrorListenerFailureDoesNotPreventOtherListeners(boolean error, boolean requestThrow) {
    List<String> calls = new ArrayList<>();
    ContextManager.register(
        new ContextListener() {
          @Override
          public boolean onCloseError(Context context, boolean manual) {
            calls.add("failing");
            if (error) {
              throw new AssertionError("listener failure");
            }
            throw new RuntimeException("listener failure");
          }
        });
    ContextManager.register(
        new ContextListener() {
          @Override
          public boolean onCloseError(Context context, boolean manual) {
            calls.add("voting");
            return requestThrow;
          }
        });
    Context outer = root().with(TEST_KEY, "outer");
    Context inner = outer.with(TEST_KEY, "inner");
    try (ContextScope scope = outer.manualAttach()) {
      try (ContextScope ignored = inner.attach()) {
        if (requestThrow) {
          RuntimeException failure = assertThrows(RuntimeException.class, scope::close);
          assertEquals("Tried to close " + outer + " scope when not on top", failure.getMessage());
        } else {
          assertDoesNotThrow(scope::close);
        }
        assertSame(inner, current());
      }
      assertSame(outer, current());
    }
    assertEquals(asList("failing", "voting"), calls);
  }
}
