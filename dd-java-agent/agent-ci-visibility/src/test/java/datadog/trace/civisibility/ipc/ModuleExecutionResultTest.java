package datadog.trace.civisibility.ipc;

import static datadog.trace.civisibility.TestUtils.nullIfToken;
import static org.junit.jupiter.api.Assertions.assertEquals;
import datadog.trace.api.DD128bTraceId;
import datadog.trace.api.DDTraceId;
import datadog.trace.test.junit.utils.tabletest.TableTestTypeConverters;
import java.nio.ByteBuffer;
import java.util.List;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverter;
import org.tabletest.junit.TypeConverterSources;

@TypeConverterSources(TableTestTypeConverters.class)
public class ModuleExecutionResultTest {
  @TableTest({
      "scenario                         | sessionIdHigh | sessionIdLow | moduleId | "
      + "coverageEnabled | testSkippingEnabled | earlyFlakeDetectionEnabled | "
      + "earlyFlakeDetectionFaulty | testManagementEnabled | hasFailedTestReplayTests | "
      + "testsSkippedTotal | testFrameworks             ",
      "all disabled                     |               | 12345        | 67890    | "
      + "false           | false               | false                      | false        "
      + "             | false                 | false                    | 0               "
      + "  | []                         ",
      "single framework                 |               | 12345        | 67890    | true "
      + "           | false               | true                       | true              "
      + "        | true                  | true                     | 1                 | "
      + "[junit/4.13.2]             ",
      "multiple frameworks              |               | 12345        | 67890    | "
      + "false           | true                | true                       | false        "
      + "             | false                 | true                     | 2               "
      + "  | [junit/4.13.2, junit/5.9.2]",
      "null framework version           | 12345         | 67890        | 67890    | "
      + "false           | false               | false                      | true         "
      + "             | true                  | false                    | 3               "
      + "  | [junit/null, junit/5.9.2]  ",
      "all enabled, null framework name | 12345         | 67890        | 67890    | true "
      + "           | true                | true                       | true              "
      + "        | true                  | true                     | Integer.MAX_VALUE | "
      + "[junit/4.13.2, null/5.9.2] "
  })
  void serializationAndDeserialization(
      Long sessionIdHigh,
      long sessionIdLow,
      long moduleId,
      boolean coverageEnabled,
      boolean testSkippingEnabled,
      boolean earlyFlakeDetectionEnabled,
      boolean earlyFlakeDetectionFaulty,
      boolean testManagementEnabled,
      boolean hasFailedTestReplayTests,
      int testsSkippedTotal,
      List<TestFramework> testFrameworks
  ) {
    DDTraceId sessionId = sessionIdHigh != null
        ? DD128bTraceId.from(sessionIdHigh, sessionIdLow)
        : DDTraceId.from(sessionIdLow);
    ModuleExecutionResult signal = new ModuleExecutionResult(
        sessionId,
        moduleId,
        coverageEnabled,
        testSkippingEnabled,
        earlyFlakeDetectionEnabled,
        earlyFlakeDetectionFaulty,
        testManagementEnabled,
        hasFailedTestReplayTests,
        testsSkippedTotal,
        testFrameworks
    );
    // when
    ByteBuffer bytes = signal.serialize();
    ModuleExecutionResult deserialized = ModuleExecutionResult.deserialize(bytes);
    // then
    assertEquals(signal, deserialized);
  }

  /**
   * Parses a {@code name/version} cell, where {@code null} stands for a missing part.
   */
  @TypeConverter
  public static TestFramework toTestFramework(String value) {
    String[] parts = value.split("/", 2);
    return new TestFramework(nullIfToken(parts[0]), nullIfToken(parts[1]));
  }
}
