package datadog.telemetry;

import static datadog.communication.ddagent.AgentShutdown.Phase.PRODUCERS;
import static datadog.communication.ddagent.AgentShutdown.Phase.RESOURCES;
import static datadog.communication.ddagent.AgentShutdown.Phase.TELEMETRY;
import static java.util.Objects.requireNonNull;

import datadog.communication.ddagent.AgentShutdown;
import datadog.communication.ddagent.DDAgentFeaturesDiscovery;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.communication.http.HttpRetryPolicy;
import datadog.telemetry.TelemetryRunnable.TelemetryPeriodicAction;
import datadog.telemetry.dependency.DependencyPeriodicAction;
import datadog.telemetry.dependency.DependencyService;
import datadog.telemetry.endpoint.EndpointPeriodicAction;
import datadog.telemetry.integration.IntegrationPeriodicAction;
import datadog.telemetry.log.LogPeriodicAction;
import datadog.telemetry.metric.CiVisibilityMetricPeriodicAction;
import datadog.telemetry.metric.ConfigInversionMetricPeriodicAction;
import datadog.telemetry.metric.CoreMetricsPeriodicAction;
import datadog.telemetry.metric.DebuggerMetricPeriodicAction;
import datadog.telemetry.metric.IastMetricPeriodicAction;
import datadog.telemetry.metric.LLMObsMetricPeriodicAction;
import datadog.telemetry.metric.OtelEnvMetricPeriodicAction;
import datadog.telemetry.metric.OtelSpiMetricPeriodicAction;
import datadog.telemetry.metric.OtlpTelemetryPeriodicAction;
import datadog.telemetry.metric.WafMetricPeriodicAction;
import datadog.telemetry.products.ProductChangeAction;
import datadog.telemetry.rum.RumPeriodicAction;
import datadog.telemetry.sca.ScaReachabilityPeriodicAction;
import datadog.trace.api.Config;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.api.civisibility.config.BazelMode;
import datadog.trace.api.iast.telemetry.Verbosity;
import datadog.trace.api.rum.RumInjector;
import datadog.trace.util.AgentThreadFactory;
import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class TelemetrySystem {

  private static final long TELEMETRY_STOP_WAIT_MILLIS = 5000L;
  private static final Logger log = LoggerFactory.getLogger(TelemetrySystem.class);

  static DependencyService createDependencyService(Instrumentation instrumentation) {
    if (instrumentation != null && Config.get().isTelemetryDependencyServiceEnabled()) {
      DependencyService dependencyService = new DependencyService();
      dependencyService.installOn(instrumentation);
      dependencyService.schedulePeriodicResolution();
      return dependencyService;
    }
    return null;
  }

  static Thread createTelemetryRunnable(
      TelemetryService telemetryService,
      DependencyService dependencyService,
      boolean telemetryMetricsEnabled,
      AgentShutdown shutdown) {
    List<TelemetryPeriodicAction> actions = new ArrayList<>();
    if (telemetryMetricsEnabled) {
      actions.add(new CoreMetricsPeriodicAction());
      actions.add(new OtelEnvMetricPeriodicAction());
      if (InstrumenterConfig.get().getTraceExtensionsPath() != null) {
        actions.add(new OtelSpiMetricPeriodicAction());
      }
      actions.add(new ConfigInversionMetricPeriodicAction());
      actions.add(new IntegrationPeriodicAction());
      actions.add(new WafMetricPeriodicAction());
      actions.add(new OtlpTelemetryPeriodicAction());
      actions.add(new DebuggerMetricPeriodicAction());
      if (Verbosity.OFF != Config.get().getIastTelemetryVerbosity()) {
        actions.add(new IastMetricPeriodicAction());
      }
      if (Config.get().isCiVisibilityEnabled() && Config.get().isCiVisibilityTelemetryEnabled()) {
        actions.add(new CiVisibilityMetricPeriodicAction());
      }
      if (Config.get().isLlmObsEnabled()) {
        actions.add(new LLMObsMetricPeriodicAction());
      }
    }
    if (null != dependencyService) {
      if (Config.get().isAppSecScaEnabled()) {
        // ScaReachabilityPeriodicAction takes over all dep reporting when SCA is enabled:
        // it merges DependencyService drains with CVE registry state into one entry per dep.
        // DependencyPeriodicAction is skipped to avoid duplicate app-dependencies-loaded entries.
        actions.add(new ScaReachabilityPeriodicAction(dependencyService));
      } else {
        actions.add(new DependencyPeriodicAction(dependencyService));
      }
    }
    if (Config.get().isTelemetryLogCollectionEnabled()) {
      actions.add(new LogPeriodicAction());
      log.debug("Telemetry log collection enabled");
    }
    if (InstrumenterConfig.get().isRumEnabled()) {
      RumInjector.enableTelemetry();
      shutdown.register(RESOURCES, RumInjector::shutdownTelemetry);
      actions.add(new RumPeriodicAction(RumInjector.getTelemetryCollector()));
    }
    actions.add(new ProductChangeAction());
    if (Config.get().isApiSecurityEndpointCollectionEnabled()) {
      actions.add(new EndpointPeriodicAction());
    }

    TelemetryRunnable telemetryRunnable = new TelemetryRunnable(telemetryService, actions);
    return AgentThreadFactory.newAgentThread(
        AgentThreadFactory.AgentThread.TELEMETRY, telemetryRunnable);
  }

  /** Called by reflection (see Agent.startTelemetry) */
  public static void startTelemetry(
      Instrumentation instrumentation, SharedCommunicationObjects sco) {
    startWorker(instrumentation, sco);
  }

  static Thread startWorker(Instrumentation instrumentation, SharedCommunicationObjects sco) {
    AgentShutdown shutdown =
        requireNonNull(sco.agentShutdown(), "Telemetry needs an agent lifecycle");
    Config config = Config.get();
    TelemetryService service = createService(config, sco);
    DependencyService dependencies = createDependencyService(instrumentation);
    if (dependencies != null) {
      shutdown.register(PRODUCERS, dependencies::stop);
    }
    Thread worker =
        createTelemetryRunnable(
            service, dependencies, config.isTelemetryMetricsEnabled(), shutdown);
    shutdown.startWorker(TELEMETRY, worker, () -> stop(worker));
    return worker;
  }

  private static TelemetryService createService(Config config, SharedCommunicationObjects sco) {
    boolean debug = config.isTelemetryDebugRequestsEnabled();

    // CI Visibility bazel mode writes telemetry to files instead of the network
    if (config.isCiVisibilityEnabled() && BazelMode.get().isPayloadFilesEnabled()) {
      String telemetryDir = BazelMode.get().getTelemetryPayloadsDir();
      log.info("[bazel mode] Writing telemetry payloads to {}", telemetryDir);
      return TelemetryService.buildFileBased(new FileBasedTelemetryClient(telemetryDir), debug);
    }

    sco.createRemaining(config);
    DDAgentFeaturesDiscovery ddAgentFeaturesDiscovery = sco.featuresDiscovery(config);

    HttpRetryPolicy.Factory httpRetryPolicy =
        config.isCiVisibilityEnabled()
            ? new HttpRetryPolicy.Factory(2, 100, 2.0, true)
            : HttpRetryPolicy.Factory.NEVER_RETRY;

    TelemetryClient agentClient =
        TelemetryClient.buildAgentClient(sco.agentHttpClient, sco.agentUrl, httpRetryPolicy);
    TelemetryClient intakeClient = TelemetryClient.buildIntakeClient(config, httpRetryPolicy);

    boolean useIntakeClientByDefault =
        config.isCiVisibilityEnabled() && config.isCiVisibilityAgentlessEnabled();
    return TelemetryService.build(
        ddAgentFeaturesDiscovery, agentClient, intakeClient, useIntakeClientByDefault, debug);
  }

  private static void stop(Thread worker) {
    worker.interrupt();
    try {
      worker.join(TELEMETRY_STOP_WAIT_MILLIS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.warn("Telemetry thread join was interrupted");
    }
    if (worker.isAlive()) {
      log.warn("Telemetry thread join was not completed");
    }
  }
}
