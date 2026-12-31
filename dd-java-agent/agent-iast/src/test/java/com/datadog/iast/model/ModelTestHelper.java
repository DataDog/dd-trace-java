package com.datadog.iast.model;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import datadog.trace.api.iast.VulnerabilityMarks;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;

/**
 * Shared helpers for IAST model tests.
 */
public final class ModelTestHelper {
  private ModelTestHelper() {
  }

  /**
   * Returns the {@link VulnerabilityType} constant with the given name.
   */
  public static VulnerabilityType vulnerabilityType(String name) throws ReflectiveOperationException {
    return (VulnerabilityType) VulnerabilityType.class.getField(name).get(null);
  }

  /**
   * Returns the {@link VulnerabilityMarks} constant with the given name.
   */
  public static int vulnerabilityMark(String name) throws ReflectiveOperationException {
    return VulnerabilityMarks.class.getField(name).getInt(null);
  }

  /**
   * Returns a mocked span with the given span id.
   */
  public static AgentSpan span(long spanId) {
    AgentSpan span = mock(AgentSpan.class);
    when(span.getSpanId()).thenReturn(spanId);
    return span;
  }
}
