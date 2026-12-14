package com.datadog.debugger.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datadog.debugger.probe.LogProbe;
import com.datadog.debugger.probe.MetricProbe;
import com.datadog.debugger.probe.ProbeDefinition;
import com.datadog.debugger.probe.SpanDecorationProbe;
import com.datadog.debugger.probe.SpanProbe;
import com.datadog.debugger.probe.TriggerProbe;
import datadog.trace.bootstrap.debugger.ProbeId;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ConfigurationFileLoaderTest {

  @Test
  public void load() throws Exception {
    Path probeFilePath =
        Paths.get(ConfigurationFileLoaderTest.class.getResource("/test_probe_file.json").toURI());
    Map<ProbeId, Exception> errors = new HashMap<>();
    Configuration configuration =
        ConfigurationFileLoader.from(probeFilePath, 1024 * 1024, errors::put);
    assertNotNull(configuration);
    assertTrue(errors.isEmpty(), errors.toString());
    List<ProbeDefinition> definitions = configuration.getDefinitions();
    assertEquals(6, definitions.size());
    assertInstanceOf(TriggerProbe.class, definitions.get(0));
    assertInstanceOf(MetricProbe.class, definitions.get(1));
    assertInstanceOf(LogProbe.class, definitions.get(2));
    assertInstanceOf(LogProbe.class, definitions.get(3));
    assertInstanceOf(SpanProbe.class, definitions.get(4));
    assertInstanceOf(SpanDecorationProbe.class, definitions.get(5));
  }

  @Test
  public void invalidBudgetRejectsOnlyThatProbe() throws Exception {
    Path probeFilePath =
        Paths.get(
            ConfigurationFileLoaderTest.class
                .getResource("/test_probe_file_invalid_budget.json")
                .toURI());
    Map<ProbeId, Exception> errors = new HashMap<>();
    Configuration configuration =
        ConfigurationFileLoader.from(probeFilePath, 1024 * 1024, errors::put);
    assertNotNull(configuration);
    List<ProbeDefinition> definitions = configuration.getDefinitions();
    assertEquals(2, definitions.size());
    assertEquals("valid-probe", definitions.get(0).getId());
    assertEquals("other-valid-probe", definitions.get(1).getId());
    assertEquals(1, errors.size());
    Map.Entry<ProbeId, Exception> error = errors.entrySet().iterator().next();
    assertEquals("invalid-budget-probe", error.getKey().getId());
    assertInstanceOf(IllegalArgumentException.class, error.getValue());
  }
}
