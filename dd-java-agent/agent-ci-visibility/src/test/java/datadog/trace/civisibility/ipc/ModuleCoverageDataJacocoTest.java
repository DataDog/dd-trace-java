package datadog.trace.civisibility.ipc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import datadog.trace.api.DD128bTraceId;
import datadog.trace.api.DDTraceId;
import java.nio.ByteBuffer;
import org.tabletest.junit.TableTest;

class ModuleCoverageDataJacocoTest {
  @TableTest({
      "scenario                        | sessionIdHigh | sessionIdLow | moduleId | "
      + "coverageData      ",
      "64-bit session, null coverage   |               | 12345        | 67890    |       "
      + "            ",
      "64-bit session, empty coverage  |               | 12345        | 67890    | []    "
      + "            ",
      "128-bit session, coverage bytes | 12345         | 67890        | 67890    | [1, 2,"
      + " 3, 4, 5, 6]"
  })
  void serializationAndDeserialization(
      Long sessionIdHigh,
      long sessionIdLow,
      long moduleId,
      byte[] coverageData
  ) {
    DDTraceId sessionId = sessionIdHigh != null
        ? DD128bTraceId.from(sessionIdHigh, sessionIdLow)
        : DDTraceId.from(sessionIdLow);
    ModuleCoverageDataJacoco signal =
        new ModuleCoverageDataJacoco(sessionId, moduleId, coverageData);
    // when
    ByteBuffer bytes = signal.serialize();
    ModuleCoverageDataJacoco deserialized = ModuleCoverageDataJacoco.deserialize(bytes);
    // then
    assertEquals(signal, deserialized);
  }
}
