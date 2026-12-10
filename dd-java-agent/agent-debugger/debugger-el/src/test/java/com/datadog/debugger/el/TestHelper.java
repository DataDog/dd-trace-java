package com.datadog.debugger.el;

import static datadog.trace.api.config.DebuggerConfig.DYNAMIC_INSTRUMENTATION_REDACTED_TYPES;

import datadog.trace.api.Config;
import java.util.Properties;

public class TestHelper {
  /**
   * Creates a config that redacts some types.
   *
   * @param redactedTypes the comma-separated class names or package patterns to redact
   * @return the config
   */
  public static Config configWithRedactedTypes(String redactedTypes) {
    Properties properties = new Properties();
    properties.setProperty(DYNAMIC_INSTRUMENTATION_REDACTED_TYPES, redactedTypes);
    return Config.get(properties);
  }
}
