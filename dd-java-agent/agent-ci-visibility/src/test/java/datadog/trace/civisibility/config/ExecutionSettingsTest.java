package datadog.trace.civisibility.config;

import static datadog.trace.civisibility.TestUtils.lines;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import datadog.trace.api.civisibility.config.TestFQN;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.config.TestMetadata;
import datadog.trace.civisibility.diff.LineDiff;
import java.nio.ByteBuffer;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class ExecutionSettingsTest {
  static Stream<Arguments> testSerializationArguments() {
    return Stream.of(
        arguments(
            "all disabled with defaults",
            new ExecutionSettings(
                false,
                false,
                false,
                false,
                false,
                false,
                false,
                EarlyFlakeDetectionSettings.DEFAULT,
                DynamicAutoTestRetrySettings.DEFAULT,
                TestManagementSettings.DEFAULT,
                null,
                emptyMap(),
                emptyMap(),
                null,
                new HashSet<>(),
                new HashSet<>(),
                new HashSet<>(),
                new HashSet<>(),
                LineDiff.EMPTY,
                ConfigurationErrors.NONE
            )
        ),
        arguments(
            "skippable tests and custom retries",
            new ExecutionSettings(
                true,
                true,
                false,
                true,
                true,
                true,
                false,
                new EarlyFlakeDetectionSettings(true, emptyList(), 10),
                DynamicAutoTestRetrySettings.create(true, asList(5, 4, 3, 2, 1), emptyList()),
                new TestManagementSettings(true, 20),
                "",
                skippableTests(
                    new TestIdentifier("bc", "def", "g"),
                    new TestMetadata(true),
                    new TestIdentifier("de", "f", null),
                    new TestMetadata(false)
                ),
                emptyMap(),
                toTestFqns(new TestFQN("name", null)),
                toTestFqns(new TestFQN("b", "c")),
                toTestFqns(new TestFQN("suite", "quarantined")),
                toTestFqns(new TestFQN("suite", "disabled")),
                toTestFqns(new TestFQN("suite", "attemptToFix")),
                new LineDiff(singletonMap("path", lines())),
                ConfigurationErrors.NONE
            )
        ),
        arguments(
            "coverage and configuration errors",
            new ExecutionSettings(
                false,
                false,
                true,
                false,
                true,
                false,
                true,
                new EarlyFlakeDetectionSettings(
                    true,
                    singletonList(new ExecutionsByDuration(10, 20)),
                    10
                ),
                DynamicAutoTestRetrySettings.DEFAULT,
                new TestManagementSettings(true, 20),
                "itrCorrelationId",
                emptyMap(),
                coverage(),
                toTestFqns(new TestFQN("name", null), new TestFQN("b", "c")),
                toTestFqns(new TestFQN("b", "c"), new TestFQN("bb", "cc")),
                toTestFqns(
                    new TestFQN("suite", "quarantined"),
                    new TestFQN("another", "another-quarantined")
                ),
                toTestFqns(
                    new TestFQN("suite", "disabled"),
                    new TestFQN("another", "another-disabled")
                ),
                toTestFqns(
                    new TestFQN("suite", "attemptToFix"),
                    new TestFQN("another", "another-attemptToFix")
                ),
                new LineDiff(singletonMap("path", lines(1, 2, 3))),
                new ConfigurationErrors(false, true, false, true, false)
            )
        ),
        arguments(
            "all enabled",
            new ExecutionSettings(
                true,
                true,
                true,
                true,
                true,
                true,
                true,
                new EarlyFlakeDetectionSettings(
                    true,
                    asList(new ExecutionsByDuration(10, 20), new ExecutionsByDuration(30, 40)),
                    10
                ),
                DynamicAutoTestRetrySettings.DEFAULT,
                new TestManagementSettings(true, 20),
                "itrCorrelationId",
                skippableTests(
                    new TestIdentifier("bc", "def", null),
                    new TestMetadata(true),
                    new TestIdentifier("de", "f", null),
                    new TestMetadata(true)
                ),
                coverage(),
                new HashSet<>(),
                toTestFqns(new TestFQN("b", "c"), new TestFQN("bb", "cc")),
                toTestFqns(
                    new TestFQN("suite", "quarantined"),
                    new TestFQN("another", "another-quarantined")
                ),
                toTestFqns(
                    new TestFQN("suite", "disabled"),
                    new TestFQN("another", "another-disabled")
                ),
                toTestFqns(
                    new TestFQN("suite", "attemptToFix"),
                    new TestFQN("another", "another-attemptToFix")
                ),
                new LineDiff(
                    linesByPath("path", lines(1, 2, 3), "path-b", lines(1, 2, 128, 257, 999))
                ),
                new ConfigurationErrors(true, true, true, true, true)
            )
        )
    );
  }

  @ParameterizedTest(name = "test serialization: {0}")
  @MethodSource("testSerializationArguments")
  void testSerialization(String description, ExecutionSettings settings) {
    // when
    ByteBuffer serialized = ExecutionSettings.Serializer.serialize(settings);
    ExecutionSettings deserialized = ExecutionSettings.Serializer.deserialize(serialized);
    // then
    assertEquals(settings, deserialized);
  }

  private static Map<TestIdentifier, TestMetadata> skippableTests(
      TestIdentifier firstTest,
      TestMetadata firstMetadata,
      TestIdentifier secondTest,
      TestMetadata secondMetadata
  ) {
    Map<TestIdentifier, TestMetadata> skippableTests = new HashMap<>();
    skippableTests.put(firstTest, firstMetadata);
    skippableTests.put(secondTest, secondMetadata);
    return skippableTests;
  }

  private static Map<String, BitSet> coverage() {
    return linesByPath(
        "cov",
        BitSet.valueOf(new byte[] {1, 2, 3}),
        "cov2",
        BitSet.valueOf(new byte[] {4, 5, 6})
    );
  }

  private static Map<String, BitSet> linesByPath(
      String firstPath,
      BitSet firstLines,
      String secondPath,
      BitSet secondLines
  ) {
    Map<String, BitSet> linesByPath = new HashMap<>();
    linesByPath.put(firstPath, firstLines);
    linesByPath.put(secondPath, secondLines);
    return linesByPath;
  }

  private static Set<TestFQN> toTestFqns(TestFQN... tests) {
    Set<TestFQN> testFqns = new HashSet<>();
    Collections.addAll(testFqns, tests);
    return testFqns;
  }
}
