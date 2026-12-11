package com.datadog.debugger.sink;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import com.datadog.debugger.agent.ProbeStatus;
import com.datadog.debugger.agent.ProbeStatus.Builder;
import com.datadog.debugger.uploader.BatchUploader;
import com.datadog.debugger.util.MoshiHelper;
import com.datadog.debugger.util.ProbeBudget;
import com.squareup.moshi.JsonAdapter;
import datadog.trace.api.Config;
import datadog.trace.bootstrap.debugger.ProbeId;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ProbeStatusSinkTest {
  private static final String SERVICE_NAME = "service-name";
  private static final ProbeId PROBE_ID = new ProbeId(UUID.randomUUID().toString(), 12);
  private static final ProbeId PROBE_ID_NEW_VERSION = new ProbeId(PROBE_ID.getId(), 21);
  private static final ProbeId PROBE_ID2 = new ProbeId(UUID.randomUUID().toString(), 21);
  private static final String MESSAGE = "Foo";
  // in seconds = 1h
  private static final int DIAGNOSTICS_INTERVAL = 60 * 60;
  private static final Instant AFTER_INTERVAL_HAS_PASSED =
      Instant.now().plus(Duration.ofSeconds(DIAGNOSTICS_INTERVAL + 5));
  private static final Instant BEFORE_INTERVAL_HAS_PASSED =
      Instant.now().plus(Duration.ofSeconds(DIAGNOSTICS_INTERVAL - 5));
  @Mock
  private Config config;
  private Builder builder;
  private ProbeStatusSink probeStatusSink;

  @BeforeEach
  void setUp() {
    when(config.getServiceName()).thenReturn(SERVICE_NAME);
    when(config.getDynamicInstrumentationDiagnosticsInterval()).thenReturn(DIAGNOSTICS_INTERVAL);
    when(config.getDynamicInstrumentationUploadBatchSize()).thenReturn(100);
    builder = new Builder(config);
    probeStatusSink = new ProbeStatusSink(config, "http://localhost:8126/debugger/v1/input", true);
  }

  @Test
  void addReceived() {
    probeStatusSink.addReceived(PROBE_ID);
    assertEquals(
        Collections.singletonList(builder.receivedMessage(PROBE_ID)),
        probeStatusSink.getDiagnostics()
    );
  }

  @Test
  void addInstalled() {
    probeStatusSink.addInstalled(PROBE_ID);
    assertEquals(
        Collections.singletonList(builder.installedMessage(PROBE_ID)),
        probeStatusSink.getDiagnostics()
    );
  }

  @Test
  void addBlocked() {
    probeStatusSink.addBlocked(PROBE_ID);
    assertEquals(
        Collections.singletonList(builder.blockedMessage(PROBE_ID)),
        probeStatusSink.getDiagnostics()
    );
  }

  @Test
  void addError() {
    probeStatusSink.addError(PROBE_ID, MESSAGE);
    assertEquals(
        Collections.singletonList(builder.errorMessage(PROBE_ID, MESSAGE)),
        probeStatusSink.getDiagnostics()
    );
  }

  @Test
  void addEmitting() {
    probeStatusSink.addEmitting(PROBE_ID);
    assertEquals(
        Arrays.asList(builder.emittingMessage(PROBE_ID.getEncodedId())),
        probeStatusSink.getDiagnostics()
    );
  }

  @Test
  void installedThenEmitting() {
    probeStatusSink.addInstalled(PROBE_ID);
    probeStatusSink.addEmitting(PROBE_ID);
    // repeated events do not build the message again
    probeStatusSink.addEmitting(PROBE_ID);
    assertEquals(
        Arrays.asList(
            builder.installedMessage(PROBE_ID),
            builder.emittingMessage(PROBE_ID.getEncodedId())
        ),
        probeStatusSink.getDiagnostics()
    );
  }

  @Test
  void addBudgetExceeded() {
    probeStatusSink.addBudgetExceeded(PROBE_ID, hourBudget(100));
    assertEquals(
        Collections.singletonList(builder.budgetExceededMessage(PROBE_ID, 100, "HOUR")),
        probeStatusSink.getDiagnostics()
    );
  }

  @Test
  void emittingDoesNotOverrideBudgetExceeded() {
    probeStatusSink.addEmitting(PROBE_ID);
    probeStatusSink.addBudgetExceeded(PROBE_ID, hourBudget(100));
    // events let through by the rolling window must not flip the status back
    probeStatusSink.addEmitting(PROBE_ID);
    assertEquals(
        Arrays.asList(
            builder.emittingMessage(PROBE_ID.getEncodedId()),
            builder.budgetExceededMessage(PROBE_ID, 100, "HOUR")
        ),
        probeStatusSink.getDiagnostics()
    );
    probeStatusSink.addBudgetEmitting(PROBE_ID);
    assertEquals(
        Collections.singletonList(builder.emittingMessage(PROBE_ID.getEncodedId())),
        probeStatusSink.getDiagnostics()
    );
  }

  @Test
  void flushReportsBudgetRecoveryWithoutTraffic() {
    BatchUploader uploader = mock(BatchUploader.class);
    ProbeStatusSink sink = new ProbeStatusSink(config, uploader, false);
    AtomicLong now = new AtomicLong(0);
    ProbeBudget.Listener listener = new ProbeBudget.Listener() {
      @Override
      public void onBudgetExceeded(ProbeBudget budget) {
        sink.addBudgetExceeded(PROBE_ID, budget);
      }

      @Override
      public void onEmitting(ProbeBudget budget) {
        sink.addBudgetEmitting(PROBE_ID);
      }
    };
    ProbeBudget budget = ProbeBudget.create(1, ProbeBudget.Unit.HOUR, listener, now::get, 1024, 0L);
    assertTrue(budget.tryAcquire());
    assertFalse(budget.tryAcquire());
    sink.flush("tags");
    // window elapsed, no probe hit: only polling the budget can report the recovery
    now.set(Duration.ofHours(1).toMillis());
    assertEquals(Collections.emptyList(), sink.getDiagnostics(), "recovery is only polled on flush");
    sink.flush("tags");
    ArgumentCaptor<byte[]> batches = ArgumentCaptor.forClass(byte[].class);
    verify(uploader, times(2)).upload(batches.capture(), eq("tags"));
    String exceeded = new String(batches.getAllValues().get(0), StandardCharsets.UTF_8);
    String recovered = new String(batches.getAllValues().get(1), StandardCharsets.UTF_8);
    assertTrue(exceeded.contains("\"BUDGET_EXCEEDED\""), exceeded);
    assertTrue(recovered.contains("\"EMITTING\""), recovered);
    assertFalse(recovered.contains("\"BUDGET_EXCEEDED\""), recovered);
  }

  @Test
  void flushReportsExhaustionAfterRecoveryWithoutTraffic() {
    BatchUploader uploader = mock(BatchUploader.class);
    ProbeStatusSink sink = new ProbeStatusSink(config, uploader, false);
    AtomicLong now = new AtomicLong(0);
    ProbeBudget.Listener listener = new ProbeBudget.Listener() {
      @Override
      public void onBudgetExceeded(ProbeBudget budget) {
        sink.addBudgetExceeded(PROBE_ID, budget);
      }

      @Override
      public void onEmitting(ProbeBudget budget) {
        sink.addBudgetEmitting(PROBE_ID);
      }
    };
    long hour = Duration.ofHours(1).toMillis();
    ProbeBudget budget =
        ProbeBudget.create(1, ProbeBudget.Unit.HOUR, listener, now::get, 1024, 60_000L);
    assertTrue(budget.tryAcquire());
    assertFalse(budget.tryAcquire());
    sink.flush("tags");
    now.set(hour);
    assertTrue(budget.tryAcquire());
    sink.flush("tags");
    // denied right after the recovery: exhaustion throttled, then traffic stops
    now.set(hour + 1_000L);
    assertFalse(budget.tryAcquire());
    now.set(hour + 61_000L);
    sink.flush("tags");
    ArgumentCaptor<byte[]> batches = ArgumentCaptor.forClass(byte[].class);
    verify(uploader, times(3)).upload(batches.capture(), eq("tags"));
    String recovered = new String(batches.getAllValues().get(1), StandardCharsets.UTF_8);
    String exceededAgain = new String(batches.getAllValues().get(2), StandardCharsets.UTF_8);
    assertTrue(recovered.contains("\"EMITTING\""), recovered);
    assertTrue(exceededAgain.contains("\"BUDGET_EXCEEDED\""), exceededAgain);
  }

  private static ProbeBudget hourBudget(long limit) {
    return ProbeBudget.create(limit, ProbeBudget.Unit.HOUR, null);
  }

  @Test
  void addReceivedThenInstalled() {
    probeStatusSink.addReceived(PROBE_ID);
    probeStatusSink.addInstalled(PROBE_ID);
    assertEquals(
        Arrays.asList(builder.receivedMessage(PROBE_ID), builder.installedMessage(PROBE_ID)),
        probeStatusSink.getDiagnostics()
    );
  }

  @Test
  void addReceivedThenBlocked() {
    probeStatusSink.addReceived(PROBE_ID);
    probeStatusSink.addBlocked(PROBE_ID);
    assertEquals(
        Arrays.asList(builder.receivedMessage(PROBE_ID), builder.blockedMessage(PROBE_ID)),
        probeStatusSink.getDiagnostics()
    );
  }

  @Test
  void addReceivedThenError() {
    probeStatusSink.addReceived(PROBE_ID);
    probeStatusSink.addError(PROBE_ID, MESSAGE);
    assertEquals(
        Arrays.asList(builder.receivedMessage(PROBE_ID), builder.errorMessage(PROBE_ID, MESSAGE)),
        probeStatusSink.getDiagnostics()
    );
  }

  @Test
  void addReceivedThenInstalledThenError() {
    probeStatusSink.addReceived(PROBE_ID);
    probeStatusSink.addInstalled(PROBE_ID);
    probeStatusSink.addError(PROBE_ID, MESSAGE);
    assertEquals(
        Arrays.asList(
            builder.receivedMessage(PROBE_ID),
            builder.installedMessage(PROBE_ID),
            builder.errorMessage(PROBE_ID, MESSAGE)
        ),
        probeStatusSink.getDiagnostics()
    );
  }

  @Test
  void addReceivedThenInstalledThenNewVersion() {
    probeStatusSink.addReceived(PROBE_ID);
    probeStatusSink.addInstalled(PROBE_ID);
    probeStatusSink.addReceived(PROBE_ID_NEW_VERSION);
    probeStatusSink.addInstalled(PROBE_ID_NEW_VERSION);
    probeStatusSink.removeDiagnostics(PROBE_ID);
    assertEquals(
        Arrays.asList(
            builder.receivedMessage(PROBE_ID),
            builder.installedMessage(PROBE_ID),
            builder.receivedMessage(PROBE_ID_NEW_VERSION),
            builder.installedMessage(PROBE_ID_NEW_VERSION)
        ),
        probeStatusSink.getDiagnostics()
    );
    Clock fixed = Clock.fixed(AFTER_INTERVAL_HAS_PASSED, ZoneId.systemDefault());
    assertEquals(
        Collections.singletonList(builder.installedMessage(PROBE_ID_NEW_VERSION)),
        probeStatusSink.getDiagnostics(fixed)
    );
  }

  @Test
  void addErrorWithThrowable() {
    Throwable throwable = new Exception("test");
    probeStatusSink.addError(PROBE_ID, throwable);
    assertEquals(
        Collections.singletonList(builder.errorMessage(PROBE_ID, throwable)),
        probeStatusSink.getDiagnostics()
    );
  }

  @Test
  void removeDiagnostic() {
    probeStatusSink.addReceived(PROBE_ID);
    assertEquals(
        Collections.singletonList(builder.receivedMessage(PROBE_ID)),
        probeStatusSink.getDiagnostics()
    );
    probeStatusSink.removeDiagnostics(PROBE_ID);
    assertEquals(Collections.emptyList(), probeStatusSink.getDiagnostics());
  }

  @Test
  void doNotDoubleEmitMessageIfIntervalHasntPassed() {
    probeStatusSink.addError(PROBE_ID, MESSAGE);
    assertEquals(
        Collections.singletonList(builder.errorMessage(PROBE_ID, MESSAGE)),
        probeStatusSink.getDiagnostics()
    );
    assertEquals(Collections.emptyList(), probeStatusSink.getDiagnostics());
  }

  @Test
  void reemitOnInterval() {
    probeStatusSink.addReceived(PROBE_ID);
    List<ProbeStatus> expected = Collections.singletonList(builder.receivedMessage(PROBE_ID));
    assertEquals(expected, probeStatusSink.getDiagnostics());
    assertEquals(Collections.emptyList(), probeStatusSink.getDiagnostics());
    Clock fixed = Clock.fixed(AFTER_INTERVAL_HAS_PASSED, ZoneId.systemDefault());
    assertEquals(expected, probeStatusSink.getDiagnostics(fixed));
  }

  @Test
  void reemitOnlyLatestMessage() {
    probeStatusSink.addReceived(PROBE_ID);
    probeStatusSink.addError(PROBE_ID, MESSAGE);
    List<ProbeStatus> firstDiagnostics = probeStatusSink.getDiagnostics();
    assertEquals(
        Arrays.asList(builder.receivedMessage(PROBE_ID), builder.errorMessage(PROBE_ID, MESSAGE)),
        firstDiagnostics
    );
    Clock fixed = Clock.fixed(AFTER_INTERVAL_HAS_PASSED, ZoneId.systemDefault());
    List<ProbeStatus> secondDiagnostics = probeStatusSink.getDiagnostics(fixed);
    assertEquals(
        Collections.singletonList(builder.errorMessage(PROBE_ID, MESSAGE)),
        secondDiagnostics
    );
    // expect timestamp to be updated
    assertTrue(firstDiagnostics.get(1).getTimestamp() < secondDiagnostics.get(0).getTimestamp());
  }

  @Test
  void doNotReemitIfIntervalHasNotPassedBetweenAddingAndNextCall() {
    probeStatusSink.addReceived(PROBE_ID);
    assertEquals(
        Collections.singletonList(builder.receivedMessage(PROBE_ID)),
        probeStatusSink.getDiagnostics()
    );
    Clock fixed = Clock.fixed(BEFORE_INTERVAL_HAS_PASSED, ZoneId.systemDefault());
    assertEquals(Collections.emptyList(), probeStatusSink.getDiagnostics(fixed));
  }

  @Test
  void doNotReemitIfIntervalHasNotPassedBetweenAddingAndNextCallNewStatus() {
    probeStatusSink.addReceived(PROBE_ID);
    assertEquals(
        Collections.singletonList(builder.receivedMessage(PROBE_ID)),
        probeStatusSink.getDiagnostics()
    );
    probeStatusSink.addInstalled(PROBE_ID);
    Clock fixed = Clock.fixed(BEFORE_INTERVAL_HAS_PASSED, ZoneId.systemDefault());
    assertEquals(
        Collections.singletonList(builder.installedMessage(PROBE_ID)),
        probeStatusSink.getDiagnostics(fixed)
    );
  }

  @Test
  void multipleProbes() {
    ProbeId secondProbeId = new ProbeId(UUID.randomUUID().toString(), 123);
    // Emit both right-away after adding the messages
    probeStatusSink.addReceived(PROBE_ID);
    probeStatusSink.addReceived(secondProbeId);
    assertEquals(
        Arrays.asList(builder.receivedMessage(PROBE_ID), builder.receivedMessage(secondProbeId)),
        probeStatusSink.getDiagnostics()
    );
    // Change stored diagnostic for PROBE_ID
    probeStatusSink.addInstalled(PROBE_ID);
    // Assert only new (installed) message for PROBE_ID is emitted before DIAGNOSTICS_INTERVAL has
    // passed
    Instant beforeIntervalHasPassed = Instant.now();
    Clock fixed = Clock.fixed(beforeIntervalHasPassed, ZoneId.systemDefault());
    assertEquals(
        Collections.singletonList(builder.installedMessage(PROBE_ID)),
        probeStatusSink.getDiagnostics(fixed)
    );
  }

  @Test
  void doNotReemitRemovedMessage() {
    probeStatusSink.addReceived(PROBE_ID);
    assertEquals(
        Collections.singletonList(builder.receivedMessage(PROBE_ID)),
        probeStatusSink.getDiagnostics()
    );
    probeStatusSink.removeDiagnostics(PROBE_ID);
    assertEquals(Collections.emptyList(), probeStatusSink.getDiagnostics());
  }

  @Test
  void doNotReemitSameStatusAfterSentIfIntervalHasNotPassed() {
    probeStatusSink.addInstalled(PROBE_ID);
    assertEquals(
        Collections.singletonList(builder.installedMessage(PROBE_ID)),
        probeStatusSink.getDiagnostics()
    );
    probeStatusSink.addInstalled(PROBE_ID);
    assertEquals(Collections.emptyList(), probeStatusSink.getDiagnostics());
  }

  @Test
  void dropRepeatingDiagnostics() {
    probeStatusSink.addReceived(PROBE_ID);
    // enqueues only a single error message (checking if queue already have that message).
    for (int i = 1; i <= 100; i++) {
      probeStatusSink.addError(PROBE_ID, "bar");
    }
    // this will enqueue a new error message
    probeStatusSink.addError(PROBE_ID, "foo");
    assertEquals(
        Arrays.asList(
            builder.receivedMessage(PROBE_ID),
            builder.errorMessage(PROBE_ID, "bar"),
            builder.errorMessage(PROBE_ID, "foo")
        ),
        probeStatusSink.getDiagnostics()
    );
  }

  @Test
  void dealingFullQueueDroppedDiagnostics() {
    probeStatusSink.addReceived(PROBE_ID);
    // enqueues all messages
    for (int i = 1; i <= 199; i++) {
      probeStatusSink.addError(PROBE_ID, "bar " + i);
    }
    // those two messages would be dropped because the queue is full.
    // However, getDiagnostics will ensure we emit the last message for each probe once it is
    // drained
    probeStatusSink.addReceived(PROBE_ID2);
    probeStatusSink.addInstalled(PROBE_ID2);

    List<ProbeStatus> firstBatch = probeStatusSink.getDiagnostics();
    List<ProbeStatus> secondBatch = probeStatusSink.getDiagnostics();
    List<ProbeStatus> thirdBatch = probeStatusSink.getDiagnostics();
    assertEquals(100, firstBatch.size());
    assertEquals(100, secondBatch.size());
    assertEquals(1, thirdBatch.size());
    // when fetching all messages the queue will reset and only send last messages for ecah probe
    assertEquals(Arrays.asList(builder.installedMessage(PROBE_ID2)), thirdBatch);
  }

  @Test
  void flushDoesNotThrowWhenUploadFails() {
    BatchUploader uploader = mock(BatchUploader.class);
    doThrow(new RuntimeException("upload failed")).when(uploader).upload(any(), any());
    ProbeStatusSink sink = new ProbeStatusSink(config, uploader, false);
    sink.addReceived(PROBE_ID);
    assertDoesNotThrow(() -> sink.flush("tags"));
    verify(uploader).upload(any(), any());
  }

  @Test
  void roundtripSerialization() throws IOException {
    String buffer = serialize();
    deserialize(buffer);
  }

  private String serialize() {
    ProbeStatus probeStatus = builder.errorMessage(PROBE_ID, new NullPointerException("null"));
    JsonAdapter<ProbeStatus> adapter =
        MoshiHelper.createMoshiProbeStatus().adapter(ProbeStatus.class);
    return adapter.toJson(probeStatus);
  }

  private void deserialize(String buffer) throws IOException {
    JsonAdapter<ProbeStatus> adapter =
        MoshiHelper.createMoshiProbeStatus().adapter(ProbeStatus.class);
    ProbeStatus probeStatus = adapter.fromJson(buffer);
    assertEquals("dd_debugger", probeStatus.getDdSource());
    assertEquals("diagnostic", probeStatus.getType());
    assertEquals(SERVICE_NAME, probeStatus.getService());
    assertEquals("Error installing probe " + PROBE_ID + ".", probeStatus.getMessage());
    assertEquals(PROBE_ID, probeStatus.getDiagnostics().getProbeId());
    assertEquals(ProbeStatus.Status.ERROR, probeStatus.getDiagnostics().getStatus());
    assertEquals("null", probeStatus.getDiagnostics().getException().getMessage());
    assertEquals(
        "ProbeStatusSinkTest.java",
        probeStatus.getDiagnostics().getException().getStacktrace().get(0).getFileName()
    );
    assertEquals(
        "com.datadog.debugger.sink.ProbeStatusSinkTest.serialize",
        probeStatus.getDiagnostics().getException().getStacktrace().get(0).getFunction()
    );
  }
}
