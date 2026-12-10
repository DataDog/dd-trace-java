package com.datadog.profiling.controller.oracle;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.datadog.profiling.controller.jfr.JfpUtils;
import datadog.trace.api.profiling.ProfilingSnapshot;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import javax.management.ObjectName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Verifies that the Oracle JDK recording outlives its streams and is closed on final release. */
class OracleJdkRecordingDataTest {
  private static Map<String, String> eventSettings;

  private JfrMBeanHelper helper;
  private ObjectName recordingId;
  private boolean recordingClosed;

  @BeforeAll
  static void setupStatic() throws Exception {
    eventSettings = JfpUtils.readJfpResources(JfpUtils.DEFAULT_JFP, null);
  }

  @BeforeEach
  void setup() throws Exception {
    helper = new JfrMBeanHelper();
    recordingId =
        helper.newRecording(
            "recording-data-test", 100000, Duration.of(30, ChronoUnit.SECONDS), eventSettings);
    helper.stopRecording(recordingId);
    recordingClosed = false;
  }

  @AfterEach
  void cleanup() throws Exception {
    if (!recordingClosed && recordingExists()) {
      helper.closeRecording(recordingId);
    }
  }

  @Test
  void closingStreamKeepsRecordingOpen() throws Exception {
    OracleJdkRecordingData data = newRecordingData();

    try (InputStream stream = data.getStream()) {
      stream.read();
    }

    assertDoesNotThrow(
        () -> helper.getRecordingAttribute(recordingId, "Stopped"),
        "closing a stream must not close the shared recording");
    // a second listener can still open its own stream on the same recording
    try (InputStream stream = data.getStream()) {
      assertDoesNotThrow(() -> stream.read());
    }
    data.release();
    recordingClosed = true;
  }

  @Test
  void releaseClosesRecordingOnlyWhenLastReferenceIsReleased() throws Exception {
    OracleJdkRecordingData data = newRecordingData();
    data.retain();

    data.release();
    assertDoesNotThrow(
        () -> helper.getRecordingAttribute(recordingId, "Stopped"),
        "the recording must stay open while a reference remains");

    data.release();
    recordingClosed = true;
    assertThrows(
        IOException.class,
        () -> helper.getRecordingAttribute(recordingId, "Stopped"),
        "the final release must close the recording");

    // a redundant release after the final one is a no-op
    assertDoesNotThrow(data::release);
  }

  private OracleJdkRecordingData newRecordingData() {
    Instant end = Instant.now();
    return new OracleJdkRecordingData(
        "recording-data-test",
        recordingId,
        end.minusSeconds(30),
        end,
        ProfilingSnapshot.Kind.PERIODIC,
        helper);
  }

  private boolean recordingExists() {
    try {
      helper.getRecordingAttribute(recordingId, "Stopped");
      return true;
    } catch (IOException e) {
      return false;
    }
  }
}
