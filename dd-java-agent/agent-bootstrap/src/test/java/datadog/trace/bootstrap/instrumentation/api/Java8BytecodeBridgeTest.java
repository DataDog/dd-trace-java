package datadog.trace.bootstrap.instrumentation.api;

import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentBaggage;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.test.util.DDJavaSpecification;
import org.junit.jupiter.api.Test;

class Java8BytecodeBridgeTest extends DDJavaSpecification {

  @Test
  void testCurrentBaggage() {
    Baggage outer = Baggage.empty();
    Baggage inner = Baggage.empty();

    assertNull(currentBaggage());

    try (ContextScope ignored = Context.root().with(outer).attach()) {
      assertSame(outer, currentBaggage());

      try (ContextScope nested = Context.current().with(inner).attach()) {
        assertSame(inner, currentBaggage());
      }

      assertSame(outer, currentBaggage());

      try (ContextScope nested = Context.root().attach()) {
        assertNull(currentBaggage());
      }

      assertSame(outer, currentBaggage());
    }

    assertNull(currentBaggage());
  }
}
