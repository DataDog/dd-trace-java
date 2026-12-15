package datadog.trace.api.datastreams;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.context.Context;
import datadog.context.ContextScope;
import org.junit.jupiter.api.Test;

class DataStreamsServiceNameTest {

  @Test
  void carriesTheNameWhileTheScopeIsOpen() {
    try (ContextScope ignored = DataStreamsServiceName.attach("connector")) {
      assertEquals("connector", DataStreamsServiceName.current());
    }
    assertNull(DataStreamsServiceName.current());
  }

  @Test
  void attachingNullCarriesNoName() {
    try (ContextScope ignored = DataStreamsServiceName.attach(null)) {
      assertEquals(DataStreamsServiceName.NO_NAME, DataStreamsServiceName.current());
    }
    assertNull(DataStreamsServiceName.current());
  }

  @Test
  void withAddsTheNameToTheGivenContext() {
    Context named = DataStreamsServiceName.with(Context.root(), "connector");
    try (ContextScope ignored = named.attach()) {
      assertEquals("connector", DataStreamsServiceName.current());
    }
  }

  @Test
  void anInnerNameWinsUntilItsScopeCloses() {
    try (ContextScope outer = DataStreamsServiceName.attach("outer")) {
      try (ContextScope inner = DataStreamsServiceName.attach("inner")) {
        assertEquals("inner", DataStreamsServiceName.current());
      }
      assertEquals("outer", DataStreamsServiceName.current());
    }
  }
}
