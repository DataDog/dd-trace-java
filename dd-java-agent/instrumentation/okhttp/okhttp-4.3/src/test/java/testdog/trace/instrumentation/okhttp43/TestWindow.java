package testdog.trace.instrumentation.okhttp43;

import datadog.trace.api.civisibility.coverage.CoverageWindow;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;

/** A coverage window that a test opens on its thread and closes by hand. */
final class TestWindow extends CoverageWindow {

  /** Gives the window the code that runs in the context of the span's trace, as a test's span. */
  void bindTraceOf(AgentSpan span) {
    bindTrace(span.getTraceId());
  }

  void closeWindow() {
    close();
  }
}
