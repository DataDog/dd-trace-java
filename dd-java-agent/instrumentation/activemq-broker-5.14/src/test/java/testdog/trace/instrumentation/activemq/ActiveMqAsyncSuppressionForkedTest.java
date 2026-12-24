package testdog.trace.instrumentation.activemq;

import static datadog.context.Context.current;
import static datadog.context.Context.isCaptureEnabled;
import static datadog.context.Context.root;
import static datadog.context.Context.setCaptureEnabled;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextHandle;
import datadog.context.ContextKey;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.instrumentation.activemq.ActiveMqAsyncSuppressionInstrumentation;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import org.apache.activemq.broker.Broker;
import org.apache.activemq.broker.ConnectionContext;
import org.apache.activemq.broker.TransactionBroker;
import org.apache.activemq.command.ConnectionId;
import org.apache.activemq.command.LocalTransactionId;
import org.apache.activemq.command.TransactionId;
import org.apache.activemq.store.TransactionStore;
import org.apache.activemq.transaction.LocalTransaction;
import org.apache.activemq.transaction.Transaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@WithConfig(key = "trace.java_concurrent.enabled", value = "true")
class ActiveMqAsyncSuppressionForkedTest extends AbstractInstrumentationTest {
  @Test
  void matchesActualTransactionBoundary() throws Exception {
    ActiveMqAsyncSuppressionInstrumentation instrumentation =
        new ActiveMqAsyncSuppressionInstrumentation();
    assertEquals(TransactionBroker.class.getName(), instrumentation.instrumentedType());
    assertEquals(
        1,
        new TypeDescription.ForLoadedType(TransactionBroker.class)
            .getDeclaredMethods()
            .filter(named("beginTransaction"))
            .size());
    MethodDescription method =
        new MethodDescription.ForLoadedMethod(
            TransactionBroker.class.getDeclaredMethod(
                "beginTransaction", ConnectionContext.class, TransactionId.class));
    AtomicInteger registrations = new AtomicInteger();
    instrumentation.methodAdvice((matcher, adviceClass, additionalAdviceClasses) -> {
      if (matcher.matches(method)) {
        assertNotNull(adviceClass);
        assertFalse(adviceClass.isEmpty());
        registrations.incrementAndGet();
      }
    });
    assertEquals(1, registrations.get());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void beginsLocalTransactionWithSuppression(boolean captureEnabled) throws Exception {
    assertTransactionBoundary(captureEnabled, false);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void restoresCaptureAfterTransactionFailure(boolean captureEnabled) throws Exception {
    assertTransactionBoundary(captureEnabled, true);
  }

  private static void assertTransactionBoundary(boolean captureEnabled, boolean fail)
      throws Exception {
    ContextHandle checkpoint = current().checkpoint();
    boolean originalCaptureEnabled = isCaptureEnabled();
    CallerState state = new CallerState();
    try {
      Broker next = mock(Broker.class);
      TransactionStore store = mock(TransactionStore.class);
      TransactionBroker broker = new TransactionBroker(next, store);
      ConnectionContext connection = mock(ConnectionContext.class);
      LocalTransactionId transactionId = new LocalTransactionId(new ConnectionId("test"), 1);
      ConcurrentMap<TransactionId, Transaction> transactions = new ConcurrentHashMap<>();
      RuntimeException failure = new IllegalStateException("transaction getter failed");
      AtomicInteger observations = new AtomicInteger();
      when(connection.getTransactions())
          .thenAnswer(invocation -> {
            observations.incrementAndGet();
            state.assertCapture(false);
            if (fail) {
              throw failure;
            }
            return transactions;
          });

      state.caller.swap();
      setCaptureEnabled(captureEnabled);
      state.assertCapture(captureEnabled);
      if (fail) {
        assertSame(
            failure,
            assertThrows(
                RuntimeException.class, () -> broker.beginTransaction(connection, transactionId)));
      } else {
        broker.beginTransaction(connection, transactionId);
      }
      state.assertCapture(captureEnabled);
      assertEquals(1, observations.get());
      verify(connection).getTransactions();
      if (fail) {
        assertTrue(transactions.isEmpty());
      } else {
        assertEquals(1, transactions.size());
        LocalTransaction transaction =
            assertInstanceOf(LocalTransaction.class, transactions.get(transactionId));
        assertSame(transactionId, transaction.getTransactionId());
      }
      verifyNoInteractions(next, store);
    } finally {
      checkpoint.swap();
      setCaptureEnabled(originalCaptureEnabled);
    }
  }

  private static final class CallerState {
    private final Context caller =
        root().with(ContextKey.named("activemq-suppression-caller"), "caller");

    private void assertCapture(boolean captureEnabled) {
      assertSame(caller, current());
      assertEquals(captureEnabled, isCaptureEnabled());
      ContextContinuation continuation = current().capture();
      try {
        assertSame(captureEnabled ? caller : root(), continuation.context());
      } finally {
        continuation.release();
      }
    }
  }
}
