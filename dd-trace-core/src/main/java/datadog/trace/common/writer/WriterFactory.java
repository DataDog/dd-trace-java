package datadog.trace.common.writer;

import static datadog.trace.api.config.TracerConfig.PRIORITIZATION_TYPE;
import static datadog.trace.bootstrap.instrumentation.api.WriterConstants.DD_AGENT_WRITER_TYPE;
import static datadog.trace.bootstrap.instrumentation.api.WriterConstants.DD_INTAKE_WRITER_TYPE;
import static datadog.trace.bootstrap.instrumentation.api.WriterConstants.LOGGING_WRITER_TYPE;
import static datadog.trace.bootstrap.instrumentation.api.WriterConstants.MULTI_WRITER_TYPE;
import static datadog.trace.bootstrap.instrumentation.api.WriterConstants.OTLP_WRITER_TYPE;
import static datadog.trace.bootstrap.instrumentation.api.WriterConstants.PRINTING_WRITER_TYPE;
import static datadog.trace.bootstrap.instrumentation.api.WriterConstants.TRACE_STRUCTURE_WRITER_TYPE;
import static datadog.trace.common.writer.ddagent.Prioritization.ENSURE_TRACE;
import static datadog.trace.common.writer.ddagent.Prioritization.FAST_LANE;

import datadog.common.container.ServerlessInfo;
import datadog.communication.ddagent.DDAgentFeaturesDiscovery;
import datadog.communication.ddagent.DroppingPolicy;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.trace.api.Config;
import datadog.trace.api.civisibility.config.BazelMode;
import datadog.trace.api.intake.TrackType;
import datadog.trace.api.llmobs.LLMObsConfig;
import datadog.trace.common.sampling.RateByServiceTraceSampler;
import datadog.trace.common.sampling.Sampler;
import datadog.trace.common.sampling.SingleSpanSampler;
import datadog.trace.common.writer.ddagent.DDAgentApi;
import datadog.trace.common.writer.ddagent.Prioritization;
import datadog.trace.common.writer.ddagent.SpanBudget;
import datadog.trace.common.writer.ddintake.DDEvpProxyApi;
import datadog.trace.common.writer.ddintake.DDIntakeApi;
import datadog.trace.common.writer.ddintake.DDIntakeTrackTypeResolver;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.util.Strings;
import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nonnull;
import okhttp3.HttpUrl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class WriterFactory {

  private static final Logger log = LoggerFactory.getLogger(WriterFactory.class);

  /**
   * A new span budget for one writer, registered with health metrics: the configured limit, or
   * unlimited when {@code prioritization} doesn't use one. Each writer gets its own, so with
   * several writers a stalled one can't fill the budget of a healthy one; the trace objects are
   * shared between their queues, so the spans held stay bounded by one budget's worth per writer.
   */
  static SpanBudget spanBudget(
      final Prioritization prioritization, final Config config, final HealthMetrics healthMetrics) {
    SpanBudget budget = prioritization.spanBudget(config.getTraceWriterSpanBudget());
    healthMetrics.onSpanBudget(budget);
    return budget;
  }

  static Prioritization prioritization(final Config config) {
    String type = config.getWriterConfig().prioritizationType();
    try {
      return Prioritization.valueOf(type.replace('/', '_').toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      log.debug(
          "failed to parse {} for {}, defaulting to {}", type, PRIORITIZATION_TYPE, FAST_LANE);
      return FAST_LANE;
    }
  }

  public static Writer createWriter(
      final Config config,
      final SharedCommunicationObjects commObjects,
      final Sampler sampler,
      final SingleSpanSampler singleSpanSampler,
      final HealthMetrics healthMetrics) {
    return createWriter(
        config, commObjects, sampler, singleSpanSampler, healthMetrics, config.getWriterType());
  }

  @SuppressForbidden
  public static Writer createWriter(
      final Config config,
      final SharedCommunicationObjects commObjects,
      final Sampler sampler,
      final SingleSpanSampler singleSpanSampler,
      final HealthMetrics healthMetrics,
      String configuredType) {

    int flushIntervalMilliseconds = Math.round(config.getWriterConfig().flushInterval() * 1000);

    if (LOGGING_WRITER_TYPE.equals(configuredType)) {
      return new LoggingWriter();
    } else if (PRINTING_WRITER_TYPE.equals(configuredType)) {
      return new PrintingWriter(System.out, true);
    } else if (configuredType.startsWith(TRACE_STRUCTURE_WRITER_TYPE)) {
      return new TraceStructureWriter(
          Strings.replace(configuredType, TRACE_STRUCTURE_WRITER_TYPE, ""));
    } else if (configuredType.startsWith(MULTI_WRITER_TYPE)) {
      return new MultiWriter(
          config, commObjects, sampler, singleSpanSampler, healthMetrics, configuredType);
    } else if (OTLP_WRITER_TYPE.equals(configuredType)) {
      return OtlpWriter.builder()
          .endpoint(config.getOtlpTracesEndpoint())
          .headers(config.getOtlpTracesHeaders())
          .protocol(config.getOtlpTracesConfig().protocol())
          .compression(config.getOtlpTracesConfig().compression())
          .timeoutMillis(config.getOtlpTracesConfig().otlpTimeout())
          .spanSamplingRules(singleSpanSampler)
          .healthMetrics(healthMetrics)
          // OTLP always uses FAST_LANE, so it has a budget whatever the configured prioritization
          .spanBudget(spanBudget(FAST_LANE, config, healthMetrics))
          .flushIntervalMilliseconds(flushIntervalMilliseconds)
          .build();
    }

    if (!DD_AGENT_WRITER_TYPE.equals(configuredType)
        && !DD_INTAKE_WRITER_TYPE.equals(configuredType)) {
      log.warn(
          "Writer type not configured correctly: Type {} not recognized. Ignoring ",
          configuredType);
      configuredType = datadog.trace.api.ConfigDefaults.DEFAULT_AGENT_WRITER_TYPE;
    }

    Prioritization prioritization = prioritization(config);
    if (ENSURE_TRACE == prioritization) {
      log.info(
          "Using 'EnsureTrace' prioritization type. (Do not use this type if your application is running in production mode)");
    }

    DDAgentFeaturesDiscovery featuresDiscovery = commObjects.featuresDiscovery(config);
    LLMObsConfig llmObs = config.getLlmObsConfig();

    // CI Visibility payload-files mode writes traces to local files instead of the agent.
    if (config.isCiVisibilityEnabled() && BazelMode.get().isPayloadFilesEnabled()) {
      BazelMode bazelMode = BazelMode.get();
      String testsDir = bazelMode.getTestPayloadsDir();
      String coverageDir =
          config.getCiVisibilityCoverageConfig().enabled()
              ? bazelMode.getCoveragePayloadsDir()
              : null;
      log.info("[bazel mode] Payloads-in-files enabled, writing to {}", bazelMode.getPayloadsDir());

      PayloadDispatcher dispatcher = createCiVisBazelPayloadDispatcher(testsDir, coverageDir);

      TraceProcessingWorker worker =
          new TraceProcessingWorker(
              1024,
              spanBudget(prioritization, config, healthMetrics),
              healthMetrics,
              dispatcher,
              DroppingPolicy.DISABLED,
              prioritization,
              flushIntervalMilliseconds,
              TimeUnit.MILLISECONDS,
              singleSpanSampler);

      return new DDIntakeWriter(worker, dispatcher, healthMetrics, 5, TimeUnit.SECONDS, false);
    }

    // The AgentWriter doesn't support the CI Visibility protocol. If CI Visibility is
    // enabled, check if we can use the IntakeWriter instead.
    if (DD_AGENT_WRITER_TYPE.equals(configuredType) && (config.isCiVisibilityEnabled())) {
      featuresDiscovery.discoverIfOutdated();
      if (featuresDiscovery.supportsEvpProxy()
          || config.getCiVisibilityConfig().agentlessEnabled()) {
        configuredType = DD_INTAKE_WRITER_TYPE;
      } else {
        log.info(
            "CI Visibility functionality is limited. Please upgrade to Agent v6.40+ or v7.40+ or enable Agentless mode.");
      }
    }

    // In Lambda the execution environment can freeze as soon as the handler returns, before a
    // writer's periodic flush timer next fires -- flush synchronously so buffered events (e.g.
    // LLM Observability spans) aren't lost when that happens.
    boolean isServerlessDefault =
        config.isAgentConfiguredUsingDefault()
            && ServerlessInfo.get().isRunningInServerlessEnvironment();

    RemoteWriter remoteWriter;
    if (DD_INTAKE_WRITER_TYPE.equals(configuredType)) {
      final TrackType trackType = DDIntakeTrackTypeResolver.resolve(config);
      final RemoteApi remoteApi =
          createDDIntakeRemoteApi(config, llmObs, commObjects, featuresDiscovery, trackType);

      DDIntakeWriter.DDIntakeWriterBuilder builder =
          DDIntakeWriter.builder()
              .addTrack(trackType, remoteApi)
              .prioritization(prioritization)
              .healthMetrics(healthMetrics)
              .spanBudget(spanBudget(prioritization, config, healthMetrics))
              .monitoring(commObjects.monitoring)
              .singleSpanSampler(singleSpanSampler)
              .alwaysFlush(isServerlessDefault)
              .flushIntervalMilliseconds(flushIntervalMilliseconds);

      if (config.isCiVisibilityEnabled()) {
        builder.flushTimeout(5, TimeUnit.SECONDS);
      }

      if (config.getCiVisibilityCoverageConfig().enabled()) {
        final RemoteApi coverageApi =
            createDDIntakeRemoteApi(
                config, llmObs, commObjects, featuresDiscovery, TrackType.CITESTCOV);
        builder.addTrack(TrackType.CITESTCOV, coverageApi);
      }
      if (config.isLlmObsEnabled()) {
        final RemoteApi llmobsApi =
            createDDIntakeRemoteApi(
                config, llmObs, commObjects, featuresDiscovery, TrackType.LLMOBS);
        builder.addTrack(TrackType.LLMOBS, llmobsApi);
      }
      remoteWriter = builder.build();

    } else { // configuredType == DDAgentWriter
      boolean alwaysFlush = false;
      if (isServerlessDefault) {
        if (!ServerlessInfo.get().hasExtension()) {
          log.info(
              "Detected serverless environment. Serverless extension has not been detected, using PrintingWriter");
          return new PrintingWriter(System.out, true);
        } else {
          log.info(
              "Detected serverless environment. Serverless extension has been detected, using DDAgentWriter");
          alwaysFlush = true;
        }
      }

      DDAgentApi ddAgentApi =
          new DDAgentApi(
              commObjects.agentHttpClient,
              commObjects.agentUrl,
              featuresDiscovery,
              commObjects.monitoring,
              config.isNativeTracerMetricsEnabled());

      // Register whichever sampler applies agent published rates, regardless of what wraps it.
      final RateByServiceTraceSampler agentRateSampler = sampler.agentSampler();
      if (agentRateSampler != null) {
        ddAgentApi.addResponseListener(agentRateSampler);
      } else if (sampler instanceof RemoteResponseListener) {
        ddAgentApi.addResponseListener((RemoteResponseListener) sampler);
      }

      // Drop p0 (sampled-out) traces when client-side stats are being computed -- either via the
      // native agent-stats path (featuresDiscovery) or the OTLP trace metrics path
      final boolean otlpSpanMetricsEnabled = config.isOtelTracesSpanMetricsEnabled();
      final DroppingPolicy droppingPolicy =
          () -> otlpSpanMetricsEnabled || featuresDiscovery.active();

      DDAgentWriter.DDAgentWriterBuilder builder =
          DDAgentWriter.builder()
              .agentApi(ddAgentApi)
              .featureDiscovery(featuresDiscovery)
              .droppingPolicy(droppingPolicy)
              .prioritization(prioritization)
              .healthMetrics(healthMetrics)
              .spanBudget(spanBudget(prioritization, config, healthMetrics))
              .monitoring(commObjects.monitoring)
              .alwaysFlush(alwaysFlush)
              .spanSamplingRules(singleSpanSampler)
              .flushIntervalMilliseconds(flushIntervalMilliseconds);

      if (config.isCiVisibilityEnabled()) {
        builder.flushTimeout(5, TimeUnit.SECONDS);
      }

      remoteWriter = builder.build();
    }

    return remoteWriter;
  }

  @Nonnull
  private static PayloadDispatcher createCiVisBazelPayloadDispatcher(
      String testsDir, String coverageDir) {
    FileBasedPayloadDispatcher testDispatcher =
        new FileBasedPayloadDispatcher(testsDir, "tests", TrackType.CITESTCYCLE);

    PayloadDispatcher dispatcher;
    if (coverageDir != null) {
      FileBasedPayloadDispatcher covDispatcher =
          new FileBasedPayloadDispatcher(coverageDir, "coverage", TrackType.CITESTCOV);
      dispatcher = new CompositePayloadDispatcher(testDispatcher, covDispatcher);
    } else {
      dispatcher = testDispatcher;
    }
    return dispatcher;
  }

  private static RemoteApi createDDIntakeRemoteApi(
      Config config,
      LLMObsConfig llmObs,
      SharedCommunicationObjects commObjects,
      DDAgentFeaturesDiscovery featuresDiscovery,
      TrackType trackType) {
    featuresDiscovery.discoverIfOutdated();
    boolean evpProxySupported = featuresDiscovery.supportsEvpProxy();
    boolean useProxyApi = false;

    if (TrackType.LLMOBS == trackType) {
      useProxyApi = evpProxySupported && !llmObs.agentlessEnabled();
      if (!evpProxySupported && !llmObs.agentlessEnabled()) {
        // Agentless is forced due to lack of evp proxy support
        boolean agentRunning = null != featuresDiscovery.getTraceEndpoint();
        if (agentRunning) {
          log.info(
              "LLM Observability configured to use agent proxy, but not compatible with agent version {}. Please upgrade to v7.55+.",
              featuresDiscovery.getVersion());
        } else {
          log.info("LLM Observability configured to use agent proxy, but agent is not running.");
        }
        log.info("LLM Observability will use agentless data submission instead.");
      }

    } else if (TrackType.CITESTCOV == trackType || TrackType.CITESTCYCLE == trackType) {
      useProxyApi = evpProxySupported && !config.getCiVisibilityConfig().agentlessEnabled();
    }

    if (useProxyApi) {
      return DDEvpProxyApi.builder()
          .httpClient(commObjects.agentHttpClient)
          .agentUrl(commObjects.agentUrl)
          .evpProxyEndpoint(featuresDiscovery.getEvpProxyEndpoint())
          .trackType(trackType)
          .compressionEnabled(featuresDiscovery.supportsContentEncodingHeadersWithEvpProxy())
          .build();
    } else {
      HttpUrl hostUrl = null;
      String llmObsAgentlessUrl = config.getLlMObsAgentlessUrl();

      if (config.getCiVisibilityConfig().agentlessUrl() != null) {
        hostUrl = HttpUrl.get(config.getCiVisibilityConfig().agentlessUrl());
        log.info("Using host URL '{}' to report CI Visibility traces in Agentless mode.", hostUrl);
      } else if (config.isLlmObsEnabled()
          && llmObs.agentlessEnabled()
          && llmObsAgentlessUrl != null
          && !llmObsAgentlessUrl.isEmpty()) {
        hostUrl = HttpUrl.get(llmObsAgentlessUrl);
        log.info("Using host URL '{}' to report LLM Obs traces in Agentless mode.", hostUrl);
      }
      return DDIntakeApi.builder()
          .hostUrl(hostUrl)
          .httpClient(commObjects.getIntakeHttpClient())
          .apiKey(config.getApiKey())
          .trackType(trackType)
          .build();
    }
  }

  private WriterFactory() {}
}
