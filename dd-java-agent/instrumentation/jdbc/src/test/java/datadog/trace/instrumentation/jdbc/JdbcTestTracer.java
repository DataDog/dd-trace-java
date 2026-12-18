package datadog.trace.instrumentation.jdbc;

import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/** Owns a tracer for a test class that asserts JDBC span tags. */
final class JdbcTestTracer implements BeforeAllCallback, AfterAllCallback {
  private CoreTracer tracer;

  @Override
  public void beforeAll(ExtensionContext context) {
    tracer = CoreTracer.builder().writer(new ListWriter()).build();
  }

  @Override
  public void afterAll(ExtensionContext context) {
    CoreTracer activeTracer = tracer;
    tracer = null;
    if (activeTracer != null) {
      activeTracer.close();
    }
  }

  AgentSpan startSpan(String operationName) {
    return tracer.startSpan("test", operationName, null);
  }
}
