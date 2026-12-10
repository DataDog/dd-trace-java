package com.datadog.profiling.otel;

import static com.datadog.profiling.otel.JfrTools.epochNanos;
import static com.datadog.profiling.otel.JfrTools.putStackTrace;
import static com.datadog.profiling.otel.JfrTools.writeEvent;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datadog.profiling.otel.proto.OtlpProtoFields;
import com.datadog.profiling.otel.proto.ProtobufEncoder;
import datadog.trace.api.profiling.ProfilingSnapshot;
import datadog.trace.api.profiling.RecordingData;
import datadog.trace.api.profiling.RecordingInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjdk.jmc.flightrecorder.writer.api.Recording;
import org.openjdk.jmc.flightrecorder.writer.api.Recordings;
import org.openjdk.jmc.flightrecorder.writer.api.Type;
import org.openjdk.jmc.flightrecorder.writer.api.Types;

/**
 * Tests for the converter's resource lifecycle (recordings, temporary copies), the emitted profile
 * window and the dictionary entries derived from JFR events.
 */
class JfrToOtlpConverterLifecycleTest {
  private static final Instant START = Instant.parse("2020-01-01T00:00:00Z");
  private static final Instant END = START.plusSeconds(60);

  @TempDir Path tempDir;

  private JfrToOtlpConverter converter;

  @BeforeEach
  void setUp() {
    converter = new JfrToOtlpConverter();
  }

  @Test
  void callerOwnedFileIsKeptAfterConvert() throws IOException {
    Path jfrFile = writeJdkExecutionSampleRecording("caller-owned.jfr");

    converter.addFile(jfrFile, START, END).convert();

    assertTrue(Files.exists(jfrFile), "a file registered via addFile must never be deleted");
  }

  @Test
  void streamCopyIsDeletedAfterConvert() throws Exception {
    Path jfrFile = writeJdkExecutionSampleRecording("stream-source.jfr");

    try (InputStream in = Files.newInputStream(jfrFile)) {
      converter.addStream(in, START, END);
    }
    Path copy = singleEphemeralPath(converter);
    assertTrue(Files.exists(copy), "the stream copy must exist until convert() runs");

    converter.convert();

    assertFalse(Files.exists(copy), "the stream copy must be deleted by convert()");
    assertTrue(Files.exists(jfrFile), "the stream source must not be touched");
  }

  @Test
  void callerSuppliedStartBoundIsEmitted() throws IOException {
    Path jfrFile = writeJdkExecutionSampleRecording("window.jfr");

    String json = toJson(converter.addFile(jfrFile, START, END));

    assertEquals(toEpochNanos(START), longField(json, "time_unix_nano"));
    assertEquals(60_000_000_000L, longField(json, "duration_nano"));
  }

  @Test
  void preEpochWindowInitializesBothBounds() throws IOException {
    Path jfrFile = writeJdkExecutionSampleRecording("pre-epoch.jfr");
    Instant start = Instant.EPOCH.minusSeconds(10);
    Instant end = Instant.EPOCH.minusSeconds(5);

    String json = toJson(converter.addFile(jfrFile, start, end));

    assertEquals(toEpochNanos(start), longField(json, "time_unix_nano"));
    assertEquals(5_000_000_000L, longField(json, "duration_nano"));
  }

  @Test
  void linkTableSentinelIsEmptyMessage() throws IOException {
    Path jfrFile = writeExecutionSampleRecording("links.jfr", 100L, 200L);

    byte[] proto = converter.addFile(jfrFile, START, END).convert();

    byte[] dictionary =
        lengthDelimitedFields(proto, OtlpProtoFields.ProfilesData.DICTIONARY).get(0);
    List<byte[]> links =
        lengthDelimitedFields(dictionary, OtlpProtoFields.ProfilesDictionary.LINK_TABLE);
    assertEquals(2, links.size(), "expected the index-0 sentinel plus the sample's link");
    assertEquals(0, links.get(0).length, "link_table[0] must be an empty Link message");
    assertTrue(links.get(1).length > 0, "the sample's link must carry trace and span ids");
  }

  @Test
  void spanWithoutLocalRootSpanProducesNoLink() throws IOException {
    Path jfrFile = writeExecutionSampleRecording("no-root.jfr", 100L, 0L);

    String json = toJson(converter.addFile(jfrFile, START, END));

    assertFalse(json.contains("\"link_index\""), "no sample may reference a link: " + json);
    assertFalse(json.contains("\"trace_id\""), "no link may be interned: " + json);
  }

  @Test
  void functionsUseQualifiedNameAndNoFilename() throws IOException {
    Path jfrFile = tempDir.resolve("functions.jfr");
    StackTraceElement[] stack = {
      new StackTraceElement("com.example.Foo", "bar", "Foo.java", 10),
      new StackTraceElement("com.example.Foo", "bar", "Foo.java", 20)
    };
    try (Recording recording = Recordings.newRecording(jfrFile)) {
      Types types = recording.getTypes();
      Type type =
          recording.registerEventType(
              "datadog.ExecutionSample",
              t -> {
                t.addField("spanId", Types.Builtin.LONG);
                t.addField("localRootSpanId", Types.Builtin.LONG);
              });
      recording.writeEvent(
          type.asValue(v -> {
            v.putField("startTime", epochNanos());
            v.putField("spanId", 0L);
            v.putField("localRootSpanId", 0L);
            v.putField("stackTrace", st -> putStackTrace(types, st, stack));
          }));
    }

    String json = toJson(converter.addFile(jfrFile, START, END));

    List<String> strings = stringTable(json);
    Matcher function =
        Pattern.compile(
                "\\{\"name_strindex\":(\\d+),\"system_name_strindex\":(\\d+),"
                    + "\"filename_strindex\":(\\d+)")
            .matcher(json);
    assertTrue(function.find(), "function_table[0] sentinel expected: " + json);
    assertTrue(function.find(), "a function for com.example.Foo.bar expected: " + json);
    int nameIndex = Integer.parseInt(function.group(1));
    assertEquals("com.example.Foo.bar", strings.get(nameIndex));
    assertEquals(nameIndex, Integer.parseInt(function.group(2)), "system name is the full name");
    assertEquals(0, Integer.parseInt(function.group(3)), "JFR frames carry no file name");
    assertFalse(function.find(), "both frames belong to the same function: " + json);

    // the same method at two different lines must map to two distinct locations
    Matcher line =
        Pattern.compile("\"lines\":\\[\\{\"function_index\":\\d+,\"line\":(\\d+)").matcher(json);
    List<String> lines = new ArrayList<>();
    while (line.find()) {
      lines.add(line.group(1));
    }
    assertTrue(lines.contains("10") && lines.contains("20"), "locations: " + lines);
  }

  @Test
  void objectSampleWithoutSizeFieldsConverts() throws IOException {
    Path jfrFile = tempDir.resolve("alloc-no-size.jfr");
    try (Recording recording = Recordings.newRecording(jfrFile)) {
      Type type =
          recording.registerEventType(
              "datadog.ObjectSample",
              t -> {
                t.addField("spanId", Types.Builtin.LONG);
                t.addField("localRootSpanId", Types.Builtin.LONG);
              });
      writeEvent(
          recording,
          type,
          v -> {
            v.putField("spanId", 1L);
            v.putField("localRootSpanId", 2L);
          });
    }

    String json = toJson(converter.addFile(jfrFile, START, END));

    assertTrue(stringTable(json).contains("alloc-samples"), "alloc profile expected: " + json);
  }

  @Test
  void objectSampleWithOnlyOneZeroSizeOrWeightKeepsItsValues() throws IOException {
    Path jfrFile = tempDir.resolve("alloc-zero-size-or-weight.jfr");
    try (Recording recording = Recordings.newRecording(jfrFile)) {
      Type type =
          recording.registerEventType(
              "datadog.ObjectSample",
              t -> {
                t.addField("spanId", Types.Builtin.LONG);
                t.addField("localRootSpanId", Types.Builtin.LONG);
                t.addField("size", Types.Builtin.LONG);
                t.addField("weight", Types.Builtin.FLOAT);
                t.addField("allocationSize", Types.Builtin.LONG);
              });
      // zero size, non-zero weight: upscaled to 0, no allocationSize fallback
      writeObjectSample(recording, type, 0L, 2.5f, 4096L);
      // non-zero size, zero weight: upscaled to 0, no allocationSize fallback
      writeObjectSample(recording, type, 1000L, 0f, 8192L);
      // zero size and zero weight: falls back to allocationSize with weight 1
      writeObjectSample(recording, type, 0L, 0f, 16384L);
    }

    String json = toJson(converter.addFile(jfrFile, START, END));

    assertEquals(Arrays.asList(0L, 0L, 16384L), sampleValues(json));
  }

  @Test
  void zeroBytePayloadEmitsNoOriginalPayloadFields() throws IOException {
    Path empty = Files.createFile(tempDir.resolve("empty-payload.jfr"));
    converter.setIncludeOriginalPayload(true).addFile(empty, START, END);
    ProtobufEncoder encoder = new ProtobufEncoder();

    converter.encodeOriginalPayload(encoder);
    converter.reset();

    byte[] profile = encoder.toByteArray();
    assertTrue(
        lengthDelimitedFields(profile, OtlpProtoFields.Profile.ORIGINAL_PAYLOAD_FORMAT).isEmpty(),
        "original_payload_format must be omitted without payload bytes");
    assertTrue(
        lengthDelimitedFields(profile, OtlpProtoFields.Profile.ORIGINAL_PAYLOAD).isEmpty(),
        "original_payload must be omitted without payload bytes");
  }

  @Test
  void nonEmptyPayloadEmitsOriginalPayloadFields() throws IOException {
    Path jfrFile = writeJdkExecutionSampleRecording("payload.jfr");
    converter.setIncludeOriginalPayload(true).addFile(jfrFile, START, END);
    ProtobufEncoder encoder = new ProtobufEncoder();

    converter.encodeOriginalPayload(encoder);
    converter.reset();

    byte[] profile = encoder.toByteArray();
    List<byte[]> format =
        lengthDelimitedFields(profile, OtlpProtoFields.Profile.ORIGINAL_PAYLOAD_FORMAT);
    assertEquals(1, format.size());
    assertEquals("jfr", new String(format.get(0), StandardCharsets.UTF_8));
    List<byte[]> payload = lengthDelimitedFields(profile, OtlpProtoFields.Profile.ORIGINAL_PAYLOAD);
    assertEquals(1, payload.size());
    assertArrayEquals(Files.readAllBytes(jfrFile), payload.get(0));
  }

  @Test
  void resetReleasesEveryRecordingWhenOneReleaseFails() throws Exception {
    Path jfrFile = writeJdkExecutionSampleRecording("release.jfr");
    StubRecording failing = new StubRecording(jfrFile, new IllegalStateException("boom"), null);
    StubRecording healthy = new StubRecording(jfrFile, null, null);
    Path streamSource = writeJdkExecutionSampleRecording("release-stream.jfr");

    converter.addRecording(failing);
    converter.addRecording(healthy);
    try (InputStream in = Files.newInputStream(streamSource)) {
      converter.addStream(in, START, END);
    }
    Path copy = singleEphemeralPath(converter);
    // drop the callers' references so the converter holds the last ones
    failing.release();
    healthy.release();

    converter.convert();

    assertEquals(1, failing.releaseCount);
    assertEquals(1, healthy.releaseCount, "a failed release must not skip the next recording");
    assertFalse(Files.exists(copy), "a failed release must not skip the temp file cleanup");
  }

  @Test
  void getPathFailureDoesNotRetainRecording() {
    StubRecording recording = new StubRecording(null, null, new IllegalStateException("no path"));

    assertThrows(IllegalStateException.class, () -> converter.addRecording(recording));
    recording.release();

    assertEquals(1, recording.releaseCount, "the converter must not keep a reference");
  }

  private Path writeJdkExecutionSampleRecording(String name) throws IOException {
    Path jfrFile = tempDir.resolve(name);
    try (Recording recording = Recordings.newRecording(jfrFile)) {
      Type type = recording.registerEventType("jdk.ExecutionSample", t -> {});
      writeEvent(recording, type, v -> {});
    }
    return jfrFile;
  }

  private Path writeExecutionSampleRecording(String name, long spanId, long localRootSpanId)
      throws IOException {
    Path jfrFile = tempDir.resolve(name);
    try (Recording recording = Recordings.newRecording(jfrFile)) {
      Type type =
          recording.registerEventType(
              "datadog.ExecutionSample",
              t -> {
                t.addField("spanId", Types.Builtin.LONG);
                t.addField("localRootSpanId", Types.Builtin.LONG);
              });
      writeEvent(
          recording,
          type,
          v -> {
            v.putField("spanId", spanId);
            v.putField("localRootSpanId", localRootSpanId);
          });
    }
    return jfrFile;
  }

  private static void writeObjectSample(
      Recording recording, Type type, long size, float weight, long allocationSize) {
    writeEvent(
        recording,
        type,
        v -> {
          v.putField("spanId", 0L);
          v.putField("localRootSpanId", 0L);
          v.putField("size", size);
          v.putField("weight", weight);
          v.putField("allocationSize", allocationSize);
        });
  }

  private static List<Long> sampleValues(String json) {
    Matcher matcher = Pattern.compile("\"values\":\\[(-?\\d+)\\]").matcher(json);
    List<Long> values = new ArrayList<>();
    while (matcher.find()) {
      values.add(Long.parseLong(matcher.group(1)));
    }
    return values;
  }

  private static String toJson(JfrToOtlpConverter converter) throws IOException {
    return new String(converter.convert(JfrToOtlpConverter.Kind.JSON), StandardCharsets.UTF_8);
  }

  private static long toEpochNanos(Instant instant) {
    return instant.getEpochSecond() * 1_000_000_000L + instant.getNano();
  }

  private static long longField(String json, String name) {
    Matcher matcher = Pattern.compile("\"" + name + "\":(-?\\d+)").matcher(json);
    assertTrue(matcher.find(), name + " expected in: " + json);
    return Long.parseLong(matcher.group(1));
  }

  private static List<String> stringTable(String json) {
    Matcher table = Pattern.compile("\"string_table\":\\[(.*?)\\]").matcher(json);
    assertTrue(table.find(), "string_table expected in: " + json);
    List<String> strings = new ArrayList<>();
    Matcher entry = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(table.group(1));
    while (entry.find()) {
      strings.add(entry.group(1));
    }
    return strings;
  }

  private static Path singleEphemeralPath(JfrToOtlpConverter converter) throws Exception {
    Field entriesField = JfrToOtlpConverter.class.getDeclaredField("pathEntries");
    entriesField.setAccessible(true);
    Path found = null;
    for (Object entry : (Set<?>) entriesField.get(converter)) {
      Field ephemeral = entry.getClass().getDeclaredField("ephemeral");
      ephemeral.setAccessible(true);
      if (ephemeral.getBoolean(entry)) {
        assertNull(found, "exactly one stream copy expected");
        Field path = entry.getClass().getDeclaredField("path");
        path.setAccessible(true);
        found = (Path) path.get(entry);
      }
    }
    assertNotNull(found, "a stream copy expected");
    return found;
  }

  /** Returns the payloads of every length-delimited field with the given number. */
  private static List<byte[]> lengthDelimitedFields(byte[] message, int fieldNumber) {
    List<byte[]> result = new ArrayList<>();
    int[] pos = {0};
    while (pos[0] < message.length) {
      long tag = readVarint(message, pos);
      int number = (int) (tag >>> 3);
      int wireType = (int) (tag & 7);
      switch (wireType) {
        case 0:
          readVarint(message, pos);
          break;
        case 1:
          pos[0] += 8;
          break;
        case 2:
          int length = (int) readVarint(message, pos);
          if (number == fieldNumber) {
            byte[] payload = new byte[length];
            System.arraycopy(message, pos[0], payload, 0, length);
            result.add(payload);
          }
          pos[0] += length;
          break;
        case 5:
          pos[0] += 4;
          break;
        default:
          throw new IllegalStateException("unexpected wire type " + wireType);
      }
    }
    return result;
  }

  private static long readVarint(byte[] buf, int[] pos) {
    long value = 0;
    int shift = 0;
    while (true) {
      byte b = buf[pos[0]++];
      value |= (long) (b & 0x7F) << shift;
      if ((b & 0x80) == 0) {
        return value;
      }
      shift += 7;
    }
  }

  private static final class StubRecording extends RecordingData {
    private final Path path;
    private final RuntimeException releaseFailure;
    private final RuntimeException pathFailure;
    int releaseCount;

    StubRecording(Path path, RuntimeException releaseFailure, RuntimeException pathFailure) {
      super(START, END, ProfilingSnapshot.Kind.PERIODIC);
      this.path = path;
      this.releaseFailure = releaseFailure;
      this.pathFailure = pathFailure;
    }

    @Override
    public RecordingInputStream getStream() throws IOException {
      throw new IOException("file-backed stub");
    }

    @Override
    protected void doRelease() {
      releaseCount++;
      if (releaseFailure != null) {
        throw releaseFailure;
      }
    }

    @Override
    public String getName() {
      return "stub";
    }

    @Override
    public Path getPath() {
      if (pathFailure != null) {
        throw pathFailure;
      }
      return path;
    }
  }
}
