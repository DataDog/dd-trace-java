package testdog.trace.instrumentation.rxjava;

import static datadog.context.Context.isCaptureEnabled;
import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import org.junit.jupiter.api.Test;
import rx.SuppressionTestWorker;

class AsyncSuppressionTest extends AbstractInstrumentationTest {
  @Test
  void suppressesPeriodicSchedulingButPreservesOrdinaryScheduling() {
    SuppressionTestWorker worker = new SuppressionTestWorker();
    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope scope = activateSpan(parent)) {
      assertTrue(isCaptureEnabled());
      worker
        .schedulePeriodically(() -> {}, 1, 1, SECONDS)
        .unsubscribe();
      assertFalse(worker.captureEnabled());
      assertTrue(isCaptureEnabled());
      // The test worker records capture during scheduling without running the action.
      worker.schedule(() -> {}).unsubscribe();
      assertTrue(worker.captureEnabled());
    } finally {
      parent.finish();
    }
    assertTraces(trace(span().root().operationName("parent")));
  }
}
