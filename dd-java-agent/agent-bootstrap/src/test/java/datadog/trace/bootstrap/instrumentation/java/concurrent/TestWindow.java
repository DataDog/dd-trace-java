package datadog.trace.bootstrap.instrumentation.java.concurrent;

import datadog.trace.api.civisibility.coverage.CoverageWindow;

/** A coverage window that a test opens on its thread and closes by hand. */
final class TestWindow extends CoverageWindow {

  void closeWindow() {
    close();
  }
}
