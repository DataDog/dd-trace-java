package com.datadog.profiling.otel;

import static com.datadog.profiling.otel.JfrTools.epochNanos;
import static com.datadog.profiling.otel.JfrTools.putStackTrace;
import static com.datadog.profiling.otel.JfrTools.writeEvent;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openjdk.jmc.flightrecorder.writer.api.Recording;
import org.openjdk.jmc.flightrecorder.writer.api.Recordings;
import org.openjdk.jmc.flightrecorder.writer.api.Type;
import org.openjdk.jmc.flightrecorder.writer.api.Types;

/** Smoke tests for JfrToOtlpConverter using JMC JFR writer to generate test recordings. */
class JfrToOtlpConverterSmokeTest {
  @TempDir Path tempDir;

  private JfrToOtlpConverter converter;

  @BeforeEach
  void setUp() {
    converter = new JfrToOtlpConverter();
  }

  /** Registers an event type carrying the spanId/localRootSpanId trace context fields. */
  private static Type registerSpanEventType(Recording recording, String name) {
    return recording.registerEventType(
        name,
        type -> {
          type.addField("spanId", Types.Builtin.LONG);
          type.addField("localRootSpanId", Types.Builtin.LONG);
        });
  }

  private static Type registerObjectSampleType(Recording recording) {
    return recording.registerEventType(
        "datadog.ObjectSample",
        type -> {
          type.addField("spanId", Types.Builtin.LONG);
          type.addField("localRootSpanId", Types.Builtin.LONG);
          type.addField("size", Types.Builtin.LONG);
          type.addField("weight", Types.Builtin.FLOAT);
        });
  }

  private static void writeSpanEvent(Recording recording, Type type, long spanId, long rootId) {
    writeEvent(
        recording,
        type,
        valueBuilder -> {
          valueBuilder.putField("spanId", spanId);
          valueBuilder.putField("localRootSpanId", rootId);
        });
  }

  private static void writeObjectSample(
      Recording recording, Type type, long spanId, long rootId, long size, float weight) {
    writeEvent(
        recording,
        type,
        valueBuilder -> {
          valueBuilder.putField("spanId", spanId);
          valueBuilder.putField("localRootSpanId", rootId);
          valueBuilder.putField("size", size);
          valueBuilder.putField("weight", weight);
        });
  }

  /** Writes a recording holding a single span-carrying event of the given type. */
  private Path singleSpanEventRecording(String fileName, String eventType, long spanId)
      throws IOException {
    Path jfrFile = tempDir.resolve(fileName);
    try (Recording recording = Recordings.newRecording(jfrFile)) {
      writeSpanEvent(recording, registerSpanEventType(recording, eventType), spanId, spanId + 1);
    }
    return jfrFile;
  }

  private byte[] convert(Path jfrFile) throws IOException {
    byte[] result =
        converter.addFile(jfrFile, Instant.now().minusSeconds(10), Instant.now()).convert();
    assertNotNull(result);
    assertTrue(result.length > 0);
    return result;
  }

  @Test
  void convertEmptyRecording() throws IOException {
    Path jfrFile = tempDir.resolve("empty.jfr");
    try (Recording recording = Recordings.newRecording(jfrFile)) {
      // Just create an empty recording - no events
    }

    // Empty recordings produce a valid but minimal protobuf structure
    assertNotNull(
        converter.addFile(jfrFile, Instant.now().minusSeconds(10), Instant.now()).convert());
  }

  @ParameterizedTest
  @ValueSource(strings = {"jdk.ExecutionSample", "jdk.CPUTimeSample", "jdk.NativeMethodSample"})
  void convertRecordingWithJdkCpuSample(String eventType) throws IOException {
    // standard OpenJDK sampling events — the CPU sample sources in recordings produced without
    // ddprof (jdk.CPUTimeSample replaces jdk.ExecutionSample on JDK 25+ Linux)
    Path jfrFile = tempDir.resolve("jdk-cpu.jfr");
    try (Recording recording = Recordings.newRecording(jfrFile)) {
      writeEvent(recording, recording.registerEventType(eventType, type -> {}), v -> {});
    }

    // JSON output is inspected because the samples carried by the profile are only visible
    // there without a protobuf decoder — the event must surface as a cpu sample, not be
    // silently dropped
    String json =
        new String(
            converter
                .addFile(jfrFile, Instant.now().minusSeconds(10), Instant.now())
                .convert(JfrToOtlpConverter.Kind.JSON),
            StandardCharsets.UTF_8);

    assertTrue(json.contains("\"values\""), eventType + " must produce a sample, got: " + json);
  }

  @Test
  void derivedTimeBoundsOverrideSyntheticWindow() throws IOException {
    Path jfrFile = tempDir.resolve("bounds.jfr");

    try (Recording recording = Recordings.newRecording(jfrFile)) {
      Type executionSampleType = recording.registerEventType("jdk.ExecutionSample", type -> {});

      writeEvent(recording, executionSampleType, valueBuilder -> {});
    }

    // the CLI passes a wide synthetic window; with derived bounds the profile window must
    // come from the observed event timestamps instead — visible as a non-epoch start bound
    converter.setDeriveTimeBoundsFromEvents(true);
    String json =
        new String(
            converter
                .addFile(jfrFile, Instant.EPOCH, Instant.now())
                .convert(JfrToOtlpConverter.Kind.JSON),
            StandardCharsets.UTF_8);

    java.util.regex.Matcher matcher =
        java.util.regex.Pattern.compile("\"time_unix_nano\":(\\d+)").matcher(json);
    assertTrue(matcher.find(), "profile window must be present, got: " + json);
    assertTrue(
        Long.parseLong(matcher.group(1)) > 0,
        "derived start bound must not stay at the synthetic epoch value, got: " + json);
  }

  @Test
  void convertRecordingWithMultipleExecutionSamples() throws IOException {
    Path jfrFile = tempDir.resolve("multiple-cpu.jfr");

    try (Recording recording = Recordings.newRecording(jfrFile)) {
      Type executionSampleType = registerSpanEventType(recording, "datadog.ExecutionSample");

      // multiple execution sample events with different trace contexts
      writeSpanEvent(recording, executionSampleType, 100L, 200L);
      writeSpanEvent(recording, executionSampleType, 300L, 400L);
      writeSpanEvent(recording, executionSampleType, 100L, 200L); // Same as first sample
    }

    convert(jfrFile);
  }

  @Test
  void convertRecordingWithMultipleMethodSamples() throws IOException {
    Path jfrFile = tempDir.resolve("multiple-wall.jfr");

    try (Recording recording = Recordings.newRecording(jfrFile)) {
      Type methodSampleType = registerSpanEventType(recording, "datadog.MethodSample");
      for (int i = 0; i < 5; i++) {
        writeSpanEvent(recording, methodSampleType, i * 100L, i * 100L + 50);
      }
    }

    convert(jfrFile);
  }

  @Test
  void convertRecordingWithMultipleObjectSamples() throws IOException {
    Path jfrFile = tempDir.resolve("multiple-alloc.jfr");

    try (Recording recording = Recordings.newRecording(jfrFile)) {
      Type objectSampleType = registerObjectSampleType(recording);

      // multiple object sample events with varying allocation sizes
      writeObjectSample(recording, objectSampleType, 1000L, 2000L, 1024L, 3.5f);
      writeObjectSample(recording, objectSampleType, 3000L, 4000L, 2048L, 1.5f);
      writeObjectSample(recording, objectSampleType, 1000L, 2000L, 4096L, 0.8f);
    }

    convert(jfrFile);
  }

  @Test
  void convertRecordingWithMultipleMonitorSamples() throws IOException {
    Path jfrFile = tempDir.resolve("multiple-lock.jfr");

    try (Recording recording = Recordings.newRecording(jfrFile)) {
      Type monitorEnterType =
          recording.registerEventType(
              "jdk.JavaMonitorEnter", type -> type.addField("duration", Types.Builtin.LONG));

      // multiple monitor enter events with varying durations (1ms, 5ms, 10ms)
      for (long duration : new long[] {1000000L, 5000000L, 10000000L}) {
        writeEvent(recording, monitorEnterType, v -> v.putField("duration", duration));
      }
    }

    convert(jfrFile);
  }

  @Test
  void convertRecordingWithMixedEventTypes() throws IOException {
    Path jfrFile = tempDir.resolve("mixed-events.jfr");

    try (Recording recording = Recordings.newRecording(jfrFile)) {
      Type executionSampleType = registerSpanEventType(recording, "datadog.ExecutionSample");
      Type methodSampleType = registerSpanEventType(recording, "datadog.MethodSample");
      Type objectSampleType = registerObjectSampleType(recording);

      // events of different types with same trace context
      writeSpanEvent(recording, executionSampleType, 9999L, 8888L);
      writeSpanEvent(recording, methodSampleType, 9999L, 8888L);
      writeObjectSample(recording, objectSampleType, 9999L, 8888L, 4096L, 1.1f);
      writeSpanEvent(recording, executionSampleType, 9999L, 8888L);
    }

    convert(jfrFile);
  }

  @Test
  void convertRecordingWithThousandsOfSamples() throws IOException {
    Path jfrFile = tempDir.resolve("thousands-of-samples.jfr");

    // 10,000 ExecutionSample events: 100 unique trace contexts, each repeated 100 times
    try (Recording recording = Recordings.newRecording(jfrFile)) {
      Type executionSampleType = registerSpanEventType(recording, "datadog.ExecutionSample");
      for (int contextId = 0; contextId < 100; contextId++) {
        for (int repeat = 0; repeat < 100; repeat++) {
          writeSpanEvent(recording, executionSampleType, 10000L + contextId, 20000L + contextId);
        }
      }
    }

    convert(jfrFile);
  }

  @Test
  void convertRecordingWithRandomStacktraceDepths() throws IOException {
    Path jfrFile = tempDir.resolve("random-stacks.jfr");

    try (Recording recording = Recordings.newRecording(jfrFile)) {
      Types types = recording.getTypes();

      // stackTrace field is added automatically for event types
      Type executionSampleType = registerSpanEventType(recording, "datadog.ExecutionSample");

      // events with random stack traces of varying depths (5-128 frames) to exercise
      // deduplication with a diverse but manageable memory footprint
      java.util.Random random = new java.util.Random(42); // Fixed seed for reproducibility
      for (int i = 0; i < 5000; i++) {
        int stackDepth = 5 + random.nextInt(124);
        StackTraceElement[] stackTrace = new StackTraceElement[stackDepth];
        for (int frameIdx = 0; frameIdx < stackDepth; frameIdx++) {
          // 200 classes x 50 methods with random line numbers
          int classId = random.nextInt(200);
          stackTrace[frameIdx] =
              new StackTraceElement(
                  "com.example.Class" + classId,
                  "method" + random.nextInt(50),
                  "Class" + classId + ".java",
                  10 + random.nextInt(990));
        }

        // moderate trace context cardinality (1000 unique contexts)
        long contextId = random.nextInt(1000);
        recording.writeEvent(
            executionSampleType.asValue(valueBuilder -> {
              valueBuilder.putField("startTime", epochNanos());
              valueBuilder.putField("spanId", 50000L + contextId);
              valueBuilder.putField("localRootSpanId", 60000L + contextId);
              valueBuilder.putField(
                  "stackTrace",
                  stackTraceBuilder -> putStackTrace(types, stackTraceBuilder, stackTrace));
            }));
      }
    }

    convert(jfrFile);
  }

  @Test
  void convertEmptyRecordingToJson() throws IOException {
    Path jfrFile = tempDir.resolve("empty.jfr");
    try (Recording recording = Recordings.newRecording(jfrFile)) {
      // Just create an empty recording - no events
    }

    byte[] result =
        converter
            .addFile(jfrFile, Instant.now().minusSeconds(10), Instant.now())
            .convert(JfrToOtlpConverter.Kind.JSON);

    assertNotNull(result);
    String json = new String(result, StandardCharsets.UTF_8);
    assertTrue(json.contains("\"resource_profiles\""));
    assertTrue(json.contains("\"dictionary\""));
  }

  @Test
  void convertMultipleRecordingsWithOriginalPayload() throws IOException {
    Path jfrFile1 = singleSpanEventRecording("payload1.jfr", "datadog.ExecutionSample", 1L);
    Path jfrFile2 = singleSpanEventRecording("payload2.jfr", "datadog.MethodSample", 3L);
    long totalJfrSize = Files.size(jfrFile1) + Files.size(jfrFile2);

    Instant start = Instant.now().minusSeconds(20);
    Instant middle = Instant.now().minusSeconds(10);
    Instant end = Instant.now();

    // Convert both recordings with original payload (creates "uber-JFR")
    byte[] result =
        converter
            .setIncludeOriginalPayload(true)
            .addFile(jfrFile1, start, middle)
            .addFile(jfrFile2, middle, end)
            .convert();

    // Result should contain concatenated JFR files
    assertTrue(
        result.length >= totalJfrSize,
        "Result size " + result.length + " should be >= combined JFR size " + totalJfrSize);
  }

  @Test
  void converterResetsOriginalPayloadSetting() throws IOException {
    Path jfrFile = singleSpanEventRecording("reset-test.jfr", "datadog.ExecutionSample", 42L);
    long jfrFileSize = Files.size(jfrFile);

    // First conversion WITH payload
    converter.setIncludeOriginalPayload(true);
    byte[] result1 = convert(jfrFile);
    assertTrue(result1.length >= jfrFileSize, "First conversion should include payload");

    // Setting is preserved for reuse (not reset after convert())
    byte[] result2 = convert(jfrFile);
    assertTrue(result2.length >= jfrFileSize, "Second conversion should still include payload");

    // Explicitly disable for third conversion
    converter.setIncludeOriginalPayload(false);
    byte[] result3 = convert(jfrFile);

    // Third result should be smaller (no payload)
    assertTrue(
        result3.length < result1.length, "Third conversion without payload should be smaller");
  }
}
