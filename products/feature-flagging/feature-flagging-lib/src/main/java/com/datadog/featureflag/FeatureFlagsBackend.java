package com.datadog.featureflag;

import static datadog.trace.api.FeatureFlaggingSource.AGENTLESS;
import static datadog.trace.api.FeatureFlaggingSource.REMOTE_CONFIG;
import static datadog.trace.api.config.FeatureFlaggingConfig.FEATURE_FLAGS_CONFIGURATION_SOURCE;
import static datadog.trace.api.config.FeatureFlaggingConfig.FEATURE_FLAGS_ENABLED;
import static datadog.trace.api.config.FeatureFlaggingConfig.FEATURE_FLAGS_EVALUATION_TELEMETRY_PER_SUBJECT_OPT_OUT_ENABLED;
import static datadog.trace.api.config.FeatureFlaggingConfig.FEATURE_FLAGS_EXPERIMENTATION_OPT_OUT_MODE;
import static datadog.trace.api.config.FeatureFlaggingConfig.FEATURE_FLAGS_EXPOSURES_DATADOG_LOGGING_ENABLED;
import static datadog.trace.api.config.GeneralConfig.TRACE_DEBUG;
import static java.util.Locale.ROOT;

import datadog.communication.BackendApiFactory;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.remoteconfig.ConfigurationPoller;
import datadog.trace.api.Config;
import datadog.trace.api.TagMap;
import datadog.trace.api.featureflag.FeatureFlaggingConfig;
import datadog.trace.api.featureflag.FeatureFlaggingGateway;
import datadog.trace.api.telemetry.CoreMetricCollector;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The agent services exposed to the Feature Flags SDK instrumentation. */
public final class FeatureFlagsBackend implements FeatureFlaggingGateway.Backend, AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger(FeatureFlagsBackend.class);
  private static final String API_KEY = "api-key";
  private static final String SITE = "site";
  private static final String ENV = "env";
  private static final String SERVICE = "service";
  private static final String VERSION = "version";
  private static final String SERVICE_TAG = "service";
  private static final String AGENTLESS_BASE_URL =
      "feature.flags.configuration.source.agentless.base.url";
  private static final String AGENTLESS_POLL_INTERVAL_SECONDS =
      "feature.flags.configuration.source.agentless.poll.interval.seconds";
  private static final String AGENTLESS_REQUEST_TIMEOUT_SECONDS =
      "feature.flags.configuration.source.agentless.request.timeout.seconds";
  private static final String SPAN_ENRICHMENT_ENABLED =
      "experimental.flagging.provider.span.enrichment.enabled";
  private static final String EVALUATION_COUNTS_ENABLED = "flagging.evaluation.counts.enabled";
  // The name of RuleFlags.Feature.SERVICE_NAME in dd-trace-core.
  private static final String SERVICE_NAME_RULE = "ServiceNameTagInterceptor";

  private final SharedCommunicationObjects sco;
  private final Config config;
  private final FeatureFlaggingConfig featureFlagging;
  private final EventProxy eventProxy;
  private final SpanEnrichmentWriter spanEnrichmentWriter;
  private final CoreMetricCollector metrics;
  private final List<Runnable> shutdownListeners = new CopyOnWriteArrayList<>();
  @Nullable private final Runnable onFirstShutdownSubscription;
  private final AtomicBoolean shutdownSubscribed = new AtomicBoolean();
  private RemoteConfigServiceImpl remoteConfig;

  /**
   * @param sco the shared communication objects.
   * @param config the agent configuration.
   * @param featureFlagging the Feature Flags settings.
   * @param onFirstShutdownSubscription the action to run when the SDK first subscribes to the
   *     shutdown, or {@code null} for none.
   */
  public FeatureFlagsBackend(
      final SharedCommunicationObjects sco,
      final Config config,
      final FeatureFlaggingConfig featureFlagging,
      @Nullable final Runnable onFirstShutdownSubscription) {
    this(
        sco,
        config,
        featureFlagging,
        new EventProxy(
            new BackendApiFactory(config, sco, EventProxy.IDENTITY_HEADERS, true),
            config.getFeatureFlaggingConfigurationSource() == AGENTLESS,
            config.getFeatureFlaggingConfigurationSource() == AGENTLESS
                && config.getApiKey() != null
                && !config.getApiKey().trim().isEmpty()),
        SpanEnrichmentWriter.getInstance(),
        CoreMetricCollector.getInstance(),
        onFirstShutdownSubscription);
  }

  FeatureFlagsBackend(
      final SharedCommunicationObjects sco,
      final Config config,
      final FeatureFlaggingConfig featureFlagging,
      final EventProxy eventProxy,
      final SpanEnrichmentWriter spanEnrichmentWriter,
      final CoreMetricCollector metrics,
      @Nullable final Runnable onFirstShutdownSubscription) {
    this.sco = sco;
    this.config = config;
    this.featureFlagging = featureFlagging;
    this.eventProxy = eventProxy;
    this.spanEnrichmentWriter = spanEnrichmentWriter;
    this.metrics = metrics;
    this.onFirstShutdownSubscription = onFirstShutdownSubscription;
  }

  /** Registers the Remote Configuration product early when it is the configuration source. */
  public void start() {
    if (this.config.getFeatureFlaggingConfigurationSource() == REMOTE_CONFIG
        && isRemoteConfigAvailable()) {
      remoteConfig().start();
    }
  }

  @Nullable
  @Override
  public String setting(final String key) {
    // Settings with agent defaults or derived values resolve through the agent configuration.
    switch (key) {
      case FEATURE_FLAGS_ENABLED:
        return Boolean.toString(this.config.isFeatureFlaggingProviderEnabled());
      case FEATURE_FLAGS_CONFIGURATION_SOURCE:
        return this.config.getFeatureFlaggingConfigurationSource().name().toLowerCase(ROOT);
      case API_KEY:
        return this.config.getApiKey();
      case SITE:
        return this.config.getSite();
      case ENV:
        return this.config.getEnv();
      case SERVICE:
        return spanService();
      case VERSION:
        return this.config.getVersion();
      case TRACE_DEBUG:
        return Boolean.toString(this.config.isDebugEnabled());
      case AGENTLESS_BASE_URL:
        return this.featureFlagging.agentlessBaseUrl();
      case AGENTLESS_POLL_INTERVAL_SECONDS:
        return Integer.toString(this.featureFlagging.agentlessPollIntervalSeconds());
      case AGENTLESS_REQUEST_TIMEOUT_SECONDS:
        return Integer.toString(this.featureFlagging.agentlessRequestTimeoutSeconds());
      case FEATURE_FLAGS_EXPOSURES_DATADOG_LOGGING_ENABLED:
        return Boolean.toString(this.featureFlagging.exposuresDatadogLoggingEnabled());
      case FEATURE_FLAGS_EVALUATION_TELEMETRY_PER_SUBJECT_OPT_OUT_ENABLED:
        return Boolean.toString(this.featureFlagging.evaluationTelemetryPerSubjectOptOutEnabled());
      case FEATURE_FLAGS_EXPERIMENTATION_OPT_OUT_MODE:
        return this.featureFlagging.experimentationOptOutMode();
      case SPAN_ENRICHMENT_ENABLED:
        return Boolean.toString(this.featureFlagging.spanEnrichmentEnabled());
      case EVALUATION_COUNTS_ENABLED:
        return Boolean.toString(this.featureFlagging.evaluationCountsEnabled());
      default:
        // The SDK reads the settings the agent does not know from its own sources.
        return null;
    }
  }

  /**
   * The service of the tracer's spans. The tracer merges the global tags and the span tags into a
   * {@link TagMap}, which stores {@code service.name} as {@code service}, and its tag interceptor
   * makes that tag the span service. Config drops a {@code service} tag from {@code DD_TAGS} when
   * the user sets {@code DD_SERVICE}, so the tag wins only where it also wins on spans. The tracer
   * then applies {@code DD_SERVICE_MAPPING} to the span service, so this method does too.
   */
  private String spanService() {
    // The same merge as the tracer's span defaults: the span tags win over the global tags.
    final TagMap tags = TagMap.fromMap(this.config.getGlobalTags());
    tags.putAll(this.config.getSpanTags());
    final String tagged = tags.getString(SERVICE_TAG);
    final String service =
        tagged != null && this.config.isRuleEnabled(SERVICE_NAME_RULE)
            ? tagged
            : this.config.getServiceName();
    // The same lookup as the tracer's TraceCollector.mapServiceName.
    return this.config.getServiceMapping().getOrDefault(service, service);
  }

  @Override
  public boolean isRemoteConfigAvailable() {
    return this.config.isRemoteConfigEnabled();
  }

  @Override
  public AutoCloseable subscribeRemoteConfig(final Consumer<byte[]> listener) {
    return remoteConfig().subscribe(listener);
  }

  private synchronized RemoteConfigServiceImpl remoteConfig() {
    if (this.remoteConfig == null) {
      final ConfigurationPoller poller = this.sco.configurationPoller(this.config);
      if (poller == null) {
        throw new IllegalStateException("Remote Configuration is not available");
      }
      this.remoteConfig = new RemoteConfigServiceImpl(poller);
    }
    return this.remoteConfig;
  }

  @Override
  public boolean isEventProxyAvailable() {
    return this.eventProxy.isAvailable();
  }

  @Override
  public boolean postEvent(final String route, final byte[] json) throws IOException {
    return this.eventProxy.post(route, json);
  }

  @Override
  public void count(final String metric, final long value, @Nullable final String reason) {
    this.metrics.count(metric, value, reason == null ? null : "reason:" + reason);
  }

  @Override
  public void enrichSerialId(
      final int serialId, final boolean doLog, @Nullable final String targetingKey) {
    this.spanEnrichmentWriter.serialId(serialId, doLog, targetingKey);
  }

  @Override
  public void enrichRuntimeDefault(final String flagKey, @Nullable final Object defaultValue) {
    this.spanEnrichmentWriter.runtimeDefault(flagKey, defaultValue);
  }

  @Override
  public AutoCloseable subscribeShutdown(final Runnable listener) {
    this.shutdownListeners.add(listener);
    if (this.onFirstShutdownSubscription != null
        && this.shutdownSubscribed.compareAndSet(false, true)) {
      this.onFirstShutdownSubscription.run();
    }
    return () -> this.shutdownListeners.remove(listener);
  }

  /**
   * Notifies the shutdown listeners, flushing the SDK while the agent services are still running,
   * then releases the backend resources.
   */
  @Override
  public void close() {
    // Run outside the lock: the SDK flush posts events and counts metrics through this backend.
    for (final Runnable listener : this.shutdownListeners) {
      try {
        listener.run();
      } catch (final RuntimeException | LinkageError e) {
        LOGGER.debug("Feature Flags shutdown listener failed", e);
      }
    }
    this.shutdownListeners.clear();
    closeResources();
  }

  private synchronized void closeResources() {
    if (this.remoteConfig != null) {
      this.remoteConfig.close();
      this.remoteConfig = null;
    }
    this.spanEnrichmentWriter.close();
  }
}
