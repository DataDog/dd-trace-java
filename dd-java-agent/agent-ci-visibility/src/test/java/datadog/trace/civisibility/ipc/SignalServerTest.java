package datadog.trace.civisibility.ipc;

import static datadog.trace.civisibility.ipc.AckResponse.INSTANCE;
import static datadog.trace.civisibility.ipc.SignalType.MODULE_EXECUTION_RESULT;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.DDTraceId;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class SignalServerTest {

  private static final int SIGNAL_CLIENT_TIMEOUT_MILLIS = 10_000;
  private static final List<TestFramework> JUNIT_4 =
      singletonList(new TestFramework("junit", "4.13.2"));

  @Test
  void messageSendAndReceive() throws IOException {
    // given
    AtomicBoolean signalProcessed = new AtomicBoolean(false);
    ModuleExecutionResult signal =
        moduleExecutionResult(123, 456, true, true, false, false, false, true, 1);
    SignalServer server = new SignalServer();
    List<Signal> received = new ArrayList<>();

    try {
      // expect
      server.registerSignalHandler(
          MODULE_EXECUTION_RESULT,
          receivedSignal -> {
            received.add(receivedSignal);
            signalProcessed.set(true);
            return INSTANCE;
          });
      server.start();

      InetSocketAddress address = server.getAddress();
      try (SignalClient client = new SignalClient(address, SIGNAL_CLIENT_TIMEOUT_MILLIS)) {
        client.send(signal);
        // verify that the signal was processed by the server by the time send() method returns
        // (we want the send() method to be truly synchronous in that regard)
        assertTrue(signalProcessed.get());
      }

      assertEquals(1, received.size());
      assertEquals(signal, received.get(0));
    } finally {
      // cleanup
      server.stop();
    }
  }

  @Test
  void multipleMessagesSendAndReceive() throws IOException {
    // given
    ModuleExecutionResult signalA =
        moduleExecutionResult(123, 456, false, false, false, false, false, false, 0);
    ModuleExecutionResult signalB =
        moduleExecutionResult(234, 567, true, true, false, false, true, false, 1);
    SignalServer server = new SignalServer();
    List<Signal> received = new ArrayList<>();

    try {
      // when
      server.registerSignalHandler(
          MODULE_EXECUTION_RESULT,
          receivedSignal -> {
            received.add(receivedSignal);
            return INSTANCE;
          });
      server.start();

      InetSocketAddress address = server.getAddress();
      try (SignalClient client = new SignalClient(address, SIGNAL_CLIENT_TIMEOUT_MILLIS)) {
        client.send(signalA);
        client.send(signalB);
      }

      // then
      assertEquals(2, received.size());
      assertEquals(signalA, received.get(0));
      assertEquals(signalB, received.get(1));
    } finally {
      // cleanup
      server.stop();
    }
  }

  @Test
  void multipleClientsSendAndReceive() throws IOException {
    // given
    ModuleExecutionResult signalA =
        moduleExecutionResult(123, 456, true, false, true, false, true, false, 1);
    ModuleExecutionResult signalB =
        moduleExecutionResult(234, 567, false, true, false, true, false, false, 0);
    SignalServer server = new SignalServer();
    List<Signal> received = new ArrayList<>();

    try {
      // when
      server.registerSignalHandler(
          MODULE_EXECUTION_RESULT,
          receivedSignal -> {
            received.add(receivedSignal);
            return INSTANCE;
          });
      server.start();

      InetSocketAddress address = server.getAddress();
      try (SignalClient client = new SignalClient(address, SIGNAL_CLIENT_TIMEOUT_MILLIS)) {
        client.send(signalA);
      }

      try (SignalClient client = new SignalClient(address, SIGNAL_CLIENT_TIMEOUT_MILLIS)) {
        client.send(signalB);
      }

      // then
      assertEquals(2, received.size());
      assertEquals(signalA, received.get(0));
      assertEquals(signalB, received.get(1));
    } finally {
      // cleanup
      server.stop();
    }
  }

  @Test
  void clientSocketTimeout() {
    // given
    int clientTimeoutMillis = 500;
    ModuleExecutionResult signal =
        moduleExecutionResult(123, 456, false, false, false, false, false, false, 0);
    SignalServer server = new SignalServer();

    server.registerSignalHandler(
        MODULE_EXECUTION_RESULT,
        receivedSignal -> {
          try {
            Thread.sleep(clientTimeoutMillis * 2);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return INSTANCE;
        });
    server.start();

    try {
      // when
      InetSocketAddress address = server.getAddress();

      // then
      assertThrows(
          SocketTimeoutException.class,
          () -> {
            try (SignalClient client = new SignalClient(address, clientTimeoutMillis)) {
              client.send(signal);
            }
          });
    } finally {
      // cleanup
      server.stop();
    }
  }

  @Test
  void errorResponseReceipt() {
    // given
    ModuleExecutionResult signal =
        moduleExecutionResult(123, 456, true, true, false, false, true, false, 1);
    SignalServer server = new SignalServer();

    ErrorResponse errorResponse =
        new ErrorResponse("An error occurred while processing the signal");
    server.registerSignalHandler(MODULE_EXECUTION_RESULT, receivedSignal -> errorResponse);
    server.start();

    try {
      // when
      InetSocketAddress address = server.getAddress();

      // then
      IOException exception =
          assertThrows(
              IOException.class,
              () -> {
                try (SignalClient client =
                    new SignalClient(address, SIGNAL_CLIENT_TIMEOUT_MILLIS)) {
                  client.send(signal);
                }
              });
      assertEquals(SignalClient.getErrorMessage(errorResponse), exception.getMessage());
    } finally {
      // cleanup
      server.stop();
    }
  }

  private static ModuleExecutionResult moduleExecutionResult(
      long sessionId,
      long moduleId,
      boolean coverageEnabled,
      boolean testSkippingEnabled,
      boolean earlyFlakeDetectionEnabled,
      boolean earlyFlakeDetectionFaulty,
      boolean testManagementEnabled,
      boolean hasFailedTestReplayTests,
      long testsSkippedTotal) {
    return new ModuleExecutionResult(
        DDTraceId.from(sessionId),
        moduleId,
        coverageEnabled,
        testSkippingEnabled,
        earlyFlakeDetectionEnabled,
        earlyFlakeDetectionFaulty,
        testManagementEnabled,
        hasFailedTestReplayTests,
        testsSkippedTotal,
        JUNIT_4);
  }
}
