package datadog.trace.api.debugger;

import static datadog.trace.api.debugger.DistributedDebuggerConfig.DISTRIBUTED_DEBUGGER_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import org.junit.jupiter.api.Test;

class DistributedDebuggerConfigTest {
  @Test
  void readsTheSwitch() {
    assertFalse(TestConfigs.create(DISTRIBUTED_DEBUGGER_CONFIG_DESC).enabled());
    assertTrue(
        TestConfigs.create(
                DISTRIBUTED_DEBUGGER_CONFIG_DESC, "DD_DISTRIBUTED_DEBUGGER_ENABLED", "true")
            .enabled());
  }
}
