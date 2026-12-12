package testdog.trace.instrumentation.rxjava3;

import static datadog.context.Context.isCaptureEnabled;
import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import org.junit.jupiter.api.Test;

@WithConfig(key = "trace.rxjava.enabled", value = "false")
@WithConfig(key = "trace.java_concurrent.enabled", value = "true")
class AsyncSuppressionForkedTest extends AbstractInstrumentationTest {

  @Test
  void sentinelInitializationDoesNotRetainTraceWhenRxJavaInstrumentationIsDisabled()
      throws ClassNotFoundException {
    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope scope = activateSpan(parent)) {
      assertTrue(isCaptureEnabled());
      // The sentinel FutureTasks live for the lifetime of the class and never run.
      Class.forName("io.reactivex.rxjava3.internal.schedulers.AbstractDirectTask");
      assertTrue(isCaptureEnabled());
    } finally {
      parent.finish();
    }
    assertTraces(trace(span().root().operationName("parent")));
  }
}
