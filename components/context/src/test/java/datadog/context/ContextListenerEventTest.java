package datadog.context;

import static datadog.context.Context.current;
import static datadog.context.Context.root;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import javax.annotation.ParametersAreNonnullByDefault;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

@ParametersAreNonnullByDefault
class ContextListenerEventTest extends ContextTestBase {
  @Test
  void testListenersNotifiedOnAttachAndDetach() {
    TrackingListener listener = trackingListener();
    ContextManager.register(listener);
    Context context = root().with(TEST_KEY, "value");
    try (ContextScope scope = context.attach()) {
      listener.assertNewEvents("update:{root}->value");
    }
    listener.assertNewEvents("update:value->{root}");
  }

  @Test
  void testListenersNotNotifiedForSameContextAttachOrSwap() {
    TrackingListener listener = trackingListener();
    ContextManager.register(listener);
    root().attach(); // current is already root, no events
    listener.assertNoEvents();
    root().swap(); // current is already root, no events
    listener.assertNoEvents();
    Context context = root().with(TEST_KEY, "value");
    try (ContextScope scope = context.attach()) {
      listener.assertNewEvents("update:{root}->value");
    }
    listener.assertNewEvents("update:value->{root}");
  }

  @Test
  void testListenersNotNotifiedOnSameContextAttach() {
    TrackingListener listener = trackingListener();
    ContextManager.register(listener);
    Context context = root().with(TEST_KEY, "same");
    try (ContextScope outer = context.attach()) {
      listener.assertNewEvents("update:{root}->same");
      try (ContextScope noop = context.attach()) {
        assertSame(context, current());
        listener.assertNoNewEvents(); // no new events on same-context attach
      }
      listener.assertNoNewEvents(); // noop close fires no events either
    }
    listener.assertNewEvents("update:same->{root}");
  }

  @Test
  void testListenersNotNotifiedOnSameContextSwap() {
    TrackingListener listener = trackingListener();
    ContextManager.register(listener);
    Context context = root().with(TEST_KEY, "same");
    context.swap();
    listener.assertNewEvents("update:{root}->same");
    context.swap(); // same context again, no events
    listener.assertNoNewEvents();
    root().swap();
    listener.assertNewEvents("update:same->{root}");
  }

  @Test
  void testDuplicateListenerIgnored() {
    TrackingListener listener = trackingListener();
    ContextManager.register(listener);
    ContextManager.register(listener); // should be ignored
    try (ContextScope scope = root().with(TEST_KEY, "value").attach()) {}
    listener.assertEvents("update:{root}->value", "update:value->{root}");
  }

  @Test
  void testMultipleListenersAllNotified() {
    TrackingListener listener1 = trackingListener();
    TrackingListener listener2 = trackingListener();
    ContextManager.register(listener1);
    ContextManager.register(listener2);
    try (ContextScope scope = root().with(TEST_KEY, "value").attach()) {}
    listener1.assertEvents("update:{root}->value", "update:value->{root}");
    listener2.assertEvents("update:{root}->value", "update:value->{root}");
  }

  @Test
  void testSwapNotifiesListeners() {
    TrackingListener listener = trackingListener();
    ContextManager.register(listener);
    Context context = root().with(TEST_KEY, "value");
    ContextHandle previous = context.swap();
    assertSame(root(), previous);
    listener.assertNewEvents("update:{root}->value");
    previous = root().swap();
    assertSame(context, previous);
    listener.assertNewEvents("update:value->{root}");
  }

  @TableTest({
    "Scenario        | attachment",
    "automatic scope | AUTOMATIC ",
    "manual scope    | MANUAL    ",
    "resumed scope   | RESUMED   "
  })
  void closeErrorReportsExpectedAndActualContextAndSource(Attachment attachment) {
    List<Context> expectedContexts = new ArrayList<>();
    List<Context> actualContexts = new ArrayList<>();
    List<Boolean> sources = new ArrayList<>();
    ContextManager.register(
        new ContextListener() {
          @Override
          public boolean onCloseError(Context expected, Context actual, boolean manual) {
            expectedContexts.add(expected);
            actualContexts.add(actual);
            sources.add(manual);
            return false;
          }
        });
    Context outer = root().with(TEST_KEY, "outer");
    Context inner = outer.with(TEST_KEY, "inner");
    try (ContextScope scope = attachment.attach(outer)) {
      try (ContextScope ignored = inner.attach()) {
        // Closing outer before inner must report the error without unwinding either scope.
        assertDoesNotThrow(scope::close);
        assertSame(inner, current());
      }
      assertSame(outer, current());
    }
    assertEquals(1, expectedContexts.size());
    assertSame(outer, expectedContexts.get(0));
    assertEquals(1, actualContexts.size());
    assertSame(inner, actualContexts.get(0));
    assertEquals(singletonList(attachment == Attachment.MANUAL), sources);
  }

  @TableTest({
    "Scenario               | first | second",
    "neither requests throw | false | false ",
    "first requests throw   | true  | false ",
    "second requests throw  | false | true  ",
    "both request throw     | true  | true  "
  })
  void closeErrorNotifiesAllListenersBeforeThrowing(boolean first, boolean second) {
    List<String> calls = new ArrayList<>();
    ContextManager.register(closeErrorListener(calls, "first", first));
    ContextManager.register(closeErrorListener(calls, "second", second));
    Context outer = root().with(TEST_KEY, "outer");
    Context inner = outer.with(TEST_KEY, "inner");
    try (ContextScope scope = outer.attach()) {
      try (ContextScope ignored = inner.attach()) {
        Context.setCaptureEnabled(false);
        // Closing outer before inner must report the error without unwinding either scope.
        if (first || second) {
          RuntimeException failure = assertThrows(RuntimeException.class, scope::close);
          assertEquals(
              "Tried to close " + outer + " scope when " + inner + " was current",
              failure.getMessage());
        } else {
          assertDoesNotThrow(scope::close);
        }
        assertEquals(asList("first", "second"), calls);
        assertSame(inner, current());
        assertFalse(Context.isCaptureEnabled());
      }
      assertSame(outer, current());
    }
    assertEquals(asList("first", "second"), calls);
  }

  private static ContextListener closeErrorListener(
      List<String> calls, String name, boolean shouldThrow) {
    return new ContextListener() {
      @Override
      public boolean onCloseError(Context expected, Context actual, boolean manual) {
        calls.add(name);
        return shouldThrow;
      }
    };
  }

  enum Attachment {
    AUTOMATIC,
    MANUAL,
    RESUMED;

    ContextScope attach(Context context) {
      switch (this) {
        case AUTOMATIC:
          return context.attach();
        case MANUAL:
          return context.manualAttach();
        case RESUMED:
          return context.capture().resume();
        default:
          throw new AssertionError(this);
      }
    }
  }
}
