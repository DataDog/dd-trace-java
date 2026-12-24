package datadog.telemetry;

import static java.lang.Thread.State.NEW;
import static java.lang.Thread.State.TERMINATED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import datadog.communication.ddagent.DDAgentFeaturesDiscovery;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.metrics.api.Monitoring;
import datadog.telemetry.dependency.DependencyService;
import datadog.trace.api.config.GeneralConfig;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class TelemetrySystemTest {

  @Test
  void installsDependenciesTransformer() {
    Instrumentation instrumentation = mock(Instrumentation.class);

    DependencyService dependencyService = TelemetrySystem.createDependencyService(instrumentation);
    try {
      ArgumentCaptor<ClassFileTransformer> transformerCaptor =
          ArgumentCaptor.forClass(ClassFileTransformer.class);
      verify(instrumentation, times(1)).addTransformer(transformerCaptor.capture());
      assertEquals(
          "datadog.telemetry.dependency.LocationsCollectingTransformer",
          transformerCaptor.getValue().getClass().getName());
    } finally {
      dependencyService.stop();
    }
  }

  @Test
  void createTelemetryThread() {
    TelemetryService telemetryService = mock(TelemetryService.class);
    DependencyService dependencyService = mock(DependencyService.class);

    Thread thread =
        TelemetrySystem.createTelemetryRunnable(
            telemetryService,
            dependencyService,
            true,
            SharedCommunicationObjects.forAgent(false).agentShutdown());

    assertNotNull(thread);
  }

  @Test
  @WithConfig(key = GeneralConfig.SITE, value = "datad0g.com")
  @WithConfig(key = GeneralConfig.API_KEY, value = "api-key")
  void startStopTelemetrySystem() {
    Instrumentation instrumentation = mock(Instrumentation.class);

    SharedCommunicationObjects sco = sharedCommunicationObjects();
    Thread worker = TelemetrySystem.startWorker(instrumentation, sco);
    sco.agentShutdown().run();

    assertEquals(TERMINATED, worker.getState());
  }

  @Test
  void delayedStartupDoesNotLaunchAWorkerAfterShutdown() {
    SharedCommunicationObjects sco = sharedCommunicationObjects();
    sco.agentShutdown().run();

    Thread worker = TelemetrySystem.startWorker(null, sco);

    assertEquals(NEW, worker.getState());
  }

  private SharedCommunicationObjects sharedCommunicationObjects() {
    SharedCommunicationObjects sco = SharedCommunicationObjects.forAgent(false);
    sco.agentHttpClient = mock(OkHttpClient.class);
    sco.monitoring = mock(Monitoring.class);
    sco.agentUrl = HttpUrl.get("https://example.com");
    sco.setFeaturesDiscovery(mock(DDAgentFeaturesDiscovery.class));
    return sco;
  }
}
