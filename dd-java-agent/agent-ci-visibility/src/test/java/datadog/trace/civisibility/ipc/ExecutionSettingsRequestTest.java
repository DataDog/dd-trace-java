package datadog.trace.civisibility.ipc;

import static datadog.trace.civisibility.config.JvmInfo.CURRENT_JVM;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import datadog.trace.civisibility.config.JvmInfo;
import java.nio.ByteBuffer;
import java.nio.file.Paths;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.tabletest.junit.TableTest;

class ExecutionSettingsRequestTest {
  @ParameterizedTest
  @TableTest({
    "scenario           | moduleName | jvmName | jvmVersion | jvmVendor",
    "all JVM fields set | abc        | abc     | def        | ghi      ",
    "empty JVM name     | abc        | ''      | def        | ghi      ",
    "empty JVM version  | abc        | abc     | ''         | ghi      ",
    "empty JVM vendor   | abc        | abc     | def        | ''       ",
    "empty JVM fields   | abc        | ''      | ''         | ''       ",
    "null JVM name      | abc        |         | def        | ghi      ",
    "null JVM version   | abc        | abc     |            | ghi      ",
    "null JVM vendor    | abc        | abc     | def        |          ",
    "null JVM fields    | abc        |         |            |          "
  })
  @MethodSource("serializationAndDeserializationArguments")
  void serializationAndDeserialization(
      String moduleName,
      String jvmName,
      String jvmVersion,
      String jvmVendor
  ) {
    ExecutionSettingsRequest signal =
        new ExecutionSettingsRequest(moduleName, new JvmInfo(jvmName, jvmVersion, jvmVendor));
    // when
    ByteBuffer bytes = signal.serialize();
    ExecutionSettingsRequest deserialized = ExecutionSettingsRequest.deserialize(bytes);
    // then
    assertEquals(signal, deserialized);
  }

  static Stream<Arguments> serializationAndDeserializationArguments() {
    return Stream.of(
        arguments(
            Paths.get("").toString(),
            CURRENT_JVM.getName(),
            CURRENT_JVM.getVersion(),
            CURRENT_JVM.getVendor()
        ),
        arguments(null, CURRENT_JVM.getName(), CURRENT_JVM.getVersion(), CURRENT_JVM.getVendor())
    );
  }
}
