package com.datadog.profiling.otel;

import static com.datadog.profiling.otel.JfrTools.writeEvent;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjdk.jmc.flightrecorder.writer.api.Recording;
import org.openjdk.jmc.flightrecorder.writer.api.Recordings;
import org.openjdk.jmc.flightrecorder.writer.api.Type;

/** Tests the output format selection of {@link JfrToOtlpConverterCLI}. */
class JfrToOtlpConverterCLITest {
  @TempDir Path tempDir;

  private Path input;

  @BeforeEach
  void setUp() throws IOException {
    input = tempDir.resolve("input.jfr");
    try (Recording recording = Recordings.newRecording(input)) {
      Type type = recording.registerEventType("jdk.ExecutionSample", t -> {});
      writeEvent(recording, type, v -> {});
    }
  }

  @Test
  void jsonExtensionSelectsJsonOutput() throws IOException {
    Path output = tempDir.resolve("output.json");

    JfrToOtlpConverterCLI.main(new String[] {input.toString(), output.toString()});

    assertEquals('{', firstByte(output), "a .json output must be written as JSON");
  }

  @Test
  void jsonExtensionIsCaseInsensitive() throws IOException {
    Path output = tempDir.resolve("output.JSON");

    JfrToOtlpConverterCLI.main(new String[] {input.toString(), output.toString()});

    assertEquals('{', firstByte(output), "a .JSON output must be written as JSON");
  }

  @Test
  void otherExtensionSelectsProtobufOutput() throws IOException {
    Path output = tempDir.resolve("output.pb");

    JfrToOtlpConverterCLI.main(new String[] {input.toString(), output.toString()});

    assertNotEquals('{', firstByte(output), "a .pb output must be written as protobuf");
  }

  @Test
  void jsonFlagSelectsJsonOutputForAnyExtension() throws IOException {
    Path output = tempDir.resolve("output.pb");

    JfrToOtlpConverterCLI.main(new String[] {"--json", input.toString(), output.toString()});

    assertEquals('{', firstByte(output), "--json must force JSON output");
  }

  private static char firstByte(Path file) throws IOException {
    return (char) Files.readAllBytes(file)[0];
  }
}
