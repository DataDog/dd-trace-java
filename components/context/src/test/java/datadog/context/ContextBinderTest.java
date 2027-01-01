package datadog.context;

import static datadog.context.Context.current;
import static datadog.context.Context.detachFrom;
import static datadog.context.Context.from;
import static datadog.context.Context.root;
import static datadog.context.ContextTest.STRING_KEY;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class ContextBinderTest extends ContextTestBase {
  @Test
  void testAttachAndDetach() {
    // Setting up test
    Context context = root().with(STRING_KEY, "value");
    Object carrier = new Object();
    assertSame(root(), from(carrier), "Carrier expected to hold root context by default");
    // Attaching context
    context.attachTo(carrier);
    assertSame(context, from(carrier), "Carrier expected to hold new context");
    assertSame(root(), current(), "Current execution expected to stay root");
    // Detaching removes all context
    assertSame(context, detachFrom(carrier), "Detached context expected to new context");
    assertSame(root(), detachFrom(carrier), "Carrier expected to hold no more context");
    assertSame(root(), from(carrier), "Carrier expected to hold no more context");
  }

  @Test
  void testNullCarrier() {
    assertThrows(
        NullPointerException.class,
        () -> assertSame(root(), from(null), "Binder expected to return non-null context"),
        "Null carrier expected to hold root context");
    assertThrows(
        NullPointerException.class,
        () -> assertSame(root(), detachFrom(null), "Binder expected to return non-null context"),
        "Null carrier expected to hold root context");
  }

  @Test
  void testNullContext() {
    ContextBinder binder = ContextProviders.binder();
    Object carrier = new Object();
    assertThrows(
        NullPointerException.class,
        () -> binder.attachTo(carrier, null),
        "Attaching null context not expected to throw");
  }
}
