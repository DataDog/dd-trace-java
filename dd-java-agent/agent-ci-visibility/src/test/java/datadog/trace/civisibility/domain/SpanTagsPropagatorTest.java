package datadog.trace.civisibility.domain;

import static datadog.trace.bootstrap.instrumentation.api.Tags.TEST_FRAMEWORK;
import static datadog.trace.bootstrap.instrumentation.api.Tags.TEST_FRAMEWORK_VERSION;
import static datadog.trace.bootstrap.instrumentation.api.Tags.TEST_STATUS;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import datadog.trace.api.civisibility.execution.TestStatus;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.civisibility.domain.SpanTagsPropagator.TagMergeSpec;
import datadog.trace.civisibility.ipc.TestFramework;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.tabletest.junit.TableTest;

class SpanTagsPropagatorTest {
  @TableTest({
      "scenario                                  | frameworkTag   | frameworkVersionTag  "
      + "| expectedNames  | expectedVersions    ",
      "single framework with version             | [name]         | [version]            "
      + "| [name]         | [version]           ",
      "single framework without version          | [name]         |                      "
      + "| [name]         | [null]              ",
      "no framework name                         |                | [version]            "
      + "| []             | []                  ",
      "multiple frameworks with versions         | [nameA, nameB] | [versionA, versionB] "
      + "| [nameA, nameB] | [versionA, versionB]",
      "multiple frameworks without versions      | [nameA, nameB] |                      "
      + "| [nameA, nameB] | [null, null]        ",
      "multiple frameworks with partial versions | [nameA, nameB] | [versionA, null]     "
      + "| [nameA, nameB] | [versionA, null]    "
  })
  void testGetFrameworks(
      List<String> frameworkTag,
      List<String> frameworkVersionTag,
      List<String> expectedNames,
      List<String> expectedVersions
  ) {
    // when
    AgentSpan span = mock(AgentSpan.class);
    when(span.getTag(TEST_FRAMEWORK)).thenReturn(toTag(frameworkTag));
    when(span.getTag(TEST_FRAMEWORK_VERSION)).thenReturn(toTag(frameworkVersionTag));

    Collection<TestFramework> frameworks = SpanTagsPropagator.getFrameworks(span);
    // then
    assertEquals(toTestFrameworks(expectedNames, expectedVersions), frameworks);
  }

  /**
   * Builds a span tag value from table values: a single value becomes a {@code String} tag, several
   * values become a list tag. The {@code null} literal stands for a null element, since table lists
   * cannot contain null values.
   */
  private static Object toTag(List<String> values) {
    if (values == null) {
      return null;
    }
    List<String> tagValues = nullLiteralsToNull(values);
    return tagValues.size() == 1 ? tagValues.get(0) : tagValues;
  }

  private static List<TestFramework> toTestFrameworks(List<String> names, List<String> versions) {
    List<String> actualVersions = nullLiteralsToNull(versions);
    List<TestFramework> frameworks = new ArrayList<>();
    for (int i = 0; i < names.size(); i++) {
      frameworks.add(new TestFramework(names.get(i), actualVersions.get(i)));
    }
    return frameworks;
  }

  private static List<String> nullLiteralsToNull(List<String> values) {
    List<String> result = new ArrayList<>(values.size());
    for (String value : values) {
      result.add("null".equals(value) ? null : value);
    }
    return result;
  }

  @TableTest({
    "scenario                 | childStatus | parentStatus | expectedStatus",
    "pass to null             | pass        |              | pass          ",
    "pass to skip             | pass        | skip         | pass          ",
    "pass to pass (no change) | pass        | pass         |               ",
    "pass to fail (no change) | pass        | fail         |               ",
    "fail to null             | fail        |              | fail          ",
    "fail to pass             | fail        | pass         | fail          ",
    "fail to skip             | fail        | skip         | fail          ",
    "fail to fail             | fail        | fail         | fail          ",
    "skip to null             | skip        |              | skip          ",
    "skip to pass (no change) | skip        | pass         |               ",
    "skip to fail (no change) | skip        | fail         |               ",
    "skip to skip (no change) | skip        | skip         |               ",
    "null to pass (no change) |             | pass         |               "
  })
  void testStatusPropagation(
      TestStatus childStatus,
      TestStatus parentStatus,
      TestStatus expectedStatus
  ) {
    // given
    AgentSpan parentSpan = mock(AgentSpan.class);
    when(parentSpan.getTag(TEST_STATUS)).thenReturn(parentStatus);

    AgentSpan childSpan = mock(AgentSpan.class);
    when(childSpan.getTag(TEST_STATUS)).thenReturn(childStatus);

    SpanTagsPropagator propagator = new SpanTagsPropagator(parentSpan);
    // when
    propagator.propagateStatus(childSpan);
    // then
    if (expectedStatus != null) {
      verify(parentSpan).setTag(TEST_STATUS, expectedStatus);
    } else {
      verify(parentSpan, never()).setTag(eq(TEST_STATUS), (Object) any());
    }
  }

  @TableTest({
      "scenario                    | childFrameworks               | parentFrameworks    "
      + "          | expectedFrameworks                       ",
      "empty child                 | [:]                           | [JUnit: 5.8.0, "
      + "TestNG: 7.4.0] | [JUnit: 5.8.0, TestNG: 7.4.0]            ",
      "empty parent                | [JUnit: 5.8.0, TestNG: 7.4.0] | [:]                 "
      + "          | [JUnit: 5.8.0, TestNG: 7.4.0]            ",
      "child and parent are merged | [JUnit: 5.8.0, TestNG: 7.4.0] | [Spock: 2.3]        "
      + "          | [JUnit: 5.8.0, Spock: 2.3, TestNG: 7.4.0]"
  })
  void testFrameworkMerging(
      Map<String, String> childFrameworks,
      Map<String, String> parentFrameworks,
      Map<String, String> expectedFrameworks
  ) {
    // given
    AgentSpan parentSpan = mock(AgentSpan.class);
    when(parentSpan.getTag(TEST_FRAMEWORK)).thenReturn(new ArrayList<>(parentFrameworks.keySet()));
    when(parentSpan.getTag(TEST_FRAMEWORK_VERSION))
      .thenReturn(new ArrayList<>(parentFrameworks.values()));

    SpanTagsPropagator propagator = new SpanTagsPropagator(parentSpan);

    List<String> expectedNames = new ArrayList<>(expectedFrameworks.keySet());
    List<String> expectedVersions = new ArrayList<>(expectedFrameworks.values());
    // when
    propagator.mergeTestFrameworks(toTestFrameworks(childFrameworks));
    // then
    Map<String, List<String>> expectedTags = new HashMap<>();
    expectedTags.put(TEST_FRAMEWORK, expectedNames);
    expectedTags.put(TEST_FRAMEWORK_VERSION, expectedVersions);
    verify(parentSpan).setAllTags(expectedTags);
  }

  private static List<TestFramework> toTestFrameworks(Map<String, String> versionsByName) {
    List<TestFramework> frameworks = new ArrayList<>();
    for (Map.Entry<String, String> entry : versionsByName.entrySet()) {
      frameworks.add(new TestFramework(entry.getKey(), entry.getValue()));
    }
    return frameworks;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("testTagPropagationArguments")
  void testTagPropagation(
      String description,
      TagMergeSpec<?> tagSpec,
      Object childValue,
      Object parentValue,
      boolean expectedChange,
      Object expectedValue
  ) {
    // given
    AgentSpan parentSpan = mock(AgentSpan.class);
    when(parentSpan.getTag("tag")).thenReturn(parentValue);

    AgentSpan childSpan = mock(AgentSpan.class);
    when(childSpan.getTag("tag")).thenReturn(childValue);

    SpanTagsPropagator propagator = new SpanTagsPropagator(parentSpan);
    // when
    propagator.propagateTags(childSpan, tagSpec);
    // then
    if (expectedChange) {
      verify(parentSpan).setTag("tag", expectedValue);
    } else {
      verify(parentSpan, never()).setTag(eq("tag"), (Object) any());
    }
  }

  static Stream<Arguments> testTagPropagationArguments() {
    TagMergeSpec<Object> replaceSpec = TagMergeSpec.of("tag");
    TagMergeSpec<Boolean> logicalOrSpec = TagMergeSpec.of("tag", Boolean::logicalOr);
    return Stream.of(
        arguments("a and b with replace spec", replaceSpec, "a", "b", true, "a"),
        arguments("null and b with replace spec", replaceSpec, null, "b", false, "b"),
        arguments("null and null with replace spec", replaceSpec, null, null, false, null),
        arguments("true and false with logical or spec", logicalOrSpec, true, false, true, true),
        arguments("false and false with logical or spec", logicalOrSpec, false, false, true, false)
    );
  }

  @Test
  void testSynchronizedPropagation() throws InterruptedException {
    // given
    AgentSpan parentSpan = mock(AgentSpan.class);
    SpanTagsPropagator propagator = new SpanTagsPropagator(parentSpan);
    int numThreads = 9;
    CountDownLatch latch = new CountDownLatch(numThreads);
    ExecutorService executor = Executors.newFixedThreadPool(numThreads);
    List<Exception> exceptions = Collections.synchronizedList(new ArrayList<>());
    // when
    for (int i = 0; i < numThreads; i++) {
      int index = i;
      executor.submit(() -> {
        try {
          switch (index % 3) {
            case 0:
              {
                AgentSpan childSpan = mock(AgentSpan.class);
                when(childSpan.getTag(TEST_STATUS)).thenReturn(TestStatus.fail);
                propagator.propagateStatus(childSpan);
                break;
              }
            case 1:
              {
                List<TestFramework> frameworks =
                    singletonList(new TestFramework("JUnit" + index, "5." + index));
                propagator.mergeTestFrameworks(frameworks);
                break;
              }
            case 2:
              {
                String tagKey = "custom.tag." + index;
                AgentSpan childSpan = mock(AgentSpan.class);
                when(childSpan.getTag(tagKey)).thenReturn("value" + index);
                propagator.propagateTags(childSpan, TagMergeSpec.of(tagKey));
                break;
              }
            default:
              break;
          }
        } catch (Exception e) {
          exceptions.add(e);
        } finally {
          latch.countDown();
        }
      });
    }

    try {
      assertTrue(latch.await(5, TimeUnit.SECONDS));
    } finally {
      executor.shutdown();
    }
    // then
    assertEquals(emptyList(), exceptions);
    verify(parentSpan, times(3)).setTag(TEST_STATUS, TestStatus.fail);
    verify(parentSpan, times(3)).setAllTags(anyMap());
    verify(parentSpan, times(3)).setTag(startsWith("custom.tag."), (Object) startsWith("value"));
  }
}
