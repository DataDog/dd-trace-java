package datadog.trace.civisibility.config;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import datadog.trace.civisibility.ipc.serialization.Serializer;
import java.nio.ByteBuffer;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class EarlyFlakeDetectionSettingsTest {
  static Stream<Arguments> testSerializationArguments() {
    return Stream.of(
        arguments("disabled", new EarlyFlakeDetectionSettings(false, emptyList(), -1)),
        arguments("no executions", new EarlyFlakeDetectionSettings(true, emptyList(), 10)),
        arguments(
            "zero duration and executions",
            new EarlyFlakeDetectionSettings(true, singletonList(new ExecutionsByDuration(0, 0)), 10)
        ),
        arguments(
            "single execution bucket",
            new EarlyFlakeDetectionSettings(true, singletonList(new ExecutionsByDuration(1, 2)), 20)
        ),
        arguments(
            "multiple execution buckets",
            new EarlyFlakeDetectionSettings(
                true,
                asList(new ExecutionsByDuration(1, 2), new ExecutionsByDuration(3, 4)),
                30
            )
        )
    );
  }

  @ParameterizedTest(name = "test serialization: {0}")
  @MethodSource("testSerializationArguments")
  void testSerialization(String description, EarlyFlakeDetectionSettings settings) {
    // when
    Serializer serializer = new Serializer();
    EarlyFlakeDetectionSettings.Serializer.serialize(serializer, settings);

    ByteBuffer buffer = serializer.flush();
    EarlyFlakeDetectionSettings deserialized =
        EarlyFlakeDetectionSettings.Serializer.deserialize(buffer);
    // then
    assertEquals(settings, deserialized);
  }
}
