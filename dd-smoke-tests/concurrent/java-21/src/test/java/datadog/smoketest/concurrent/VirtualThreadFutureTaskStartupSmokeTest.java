package datadog.smoketest.concurrent;

import static datadog.smoketest.backend.AgentBackend.testAgent;
import static java.util.concurrent.TimeUnit.SECONDS;

import datadog.smoketest.SmokeCliApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Forked JVM: the test runner itself loads FutureTask early, which would hide the bug. */
class VirtualThreadFutureTaskStartupSmokeTest {
  @RegisterExtension
  static final SmokeCliApp app =
      SmokeCliApp.named("virtual-thread-future-task-startup")
          .mainClass(
              "datadog.smoketest.concurrent.VirtualThreadFutureTaskStartup",
              System.getProperty("datadog.smoketest.shadowJar.path"))
          .backend(testAgent())
          .skipTelemetryCheck()
          .build();

  @Test
  void futureTaskFirstLoadedByAVirtualThreadSleepIsTransformed() {
    app.assertCompletesWithValue(30, SECONDS, 0);
  }
}
