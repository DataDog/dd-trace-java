package datadog.trace.civisibility.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.civisibility.ipc.serialization.Serializer;
import java.nio.ByteBuffer;
import org.tabletest.junit.TableTest;

class TestManagementSettingsTest {

  @TableTest({
    "scenario | enabled | attemptToFixRetries",
    "default  | false   | -1                 ",
    "enabled  | true    | 10                 "
  })
  void testSerialization(boolean enabled, int attemptToFixRetries) {
    // when
    TestManagementSettings settings = new TestManagementSettings(enabled, attemptToFixRetries);
    Serializer serializer = new Serializer();
    TestManagementSettings.Serializer.serialize(serializer, settings);

    ByteBuffer buffer = serializer.flush();
    TestManagementSettings deserialized = TestManagementSettings.Serializer.deserialize(buffer);

    // then
    assertEquals(settings, deserialized);
  }
}
