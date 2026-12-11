package com.datadog.featureflag;

import static datadog.trace.api.config.FeatureFlaggingConfig.FEATURE_FLAGS_CONFIGURATION_SOURCE;
import static datadog.trace.api.config.FeatureFlaggingConfig.FEATURE_FLAGS_ENABLED;
import static datadog.trace.api.featureflag.FeatureFlaggingConfig.FEATURE_FLAGGING_CONFIG_DESC;
import static datadog.trace.api.remoteconfig.RemoteConfigConfig.REMOTE_CONFIG_CONFIG_DESC;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.communication.ddagent.DDAgentFeaturesDiscovery;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.config.test.TestConfigs;
import datadog.remoteconfig.ConfigurationPoller;
import datadog.remoteconfig.Product;
import datadog.trace.api.Config;
import datadog.trace.api.FeatureFlaggingSource;
import datadog.trace.api.featureflag.FeatureFlaggingConfig;
import datadog.trace.api.telemetry.CoreMetricCollector;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.tabletest.junit.TableTest;

@ExtendWith(WithConfigExtension.class)
class FeatureFlagsBackendTest {
  private final SharedCommunicationObjects sco = mock(SharedCommunicationObjects.class);
  private final Config config = mock(Config.class);
  private final FeatureFlaggingConfig featureFlagging =
      TestConfigs.create(FEATURE_FLAGGING_CONFIG_DESC);
  private final EventProxy eventProxy = mock(EventProxy.class);
  private final AgentSpan root = rootSpan();
  // SpanEnrichmentWriter is final, so the test drives a real one bound to a mocked root span.
  private final SpanEnrichmentWriter spanEnrichmentWriter =
      new SpanEnrichmentWriter(() -> this.root);
  private final CoreMetricCollector metrics = mock(CoreMetricCollector.class);
  private final FeatureFlagsBackend backend =
      new FeatureFlagsBackend(
          this.sco,
          this.config,
          this.featureFlagging,
          this.eventProxy,
          this.spanEnrichmentWriter,
          this.metrics,
          null);

  private static AgentSpan rootSpan() {
    final AgentSpan root = mock(AgentSpan.class);
    when(root.getLocalRootSpan()).thenReturn(root);
    return root;
  }

  @Test
  void resolvesSettingsWithAgentDefaultsFromTheAgentConfiguration() {
    when(this.config.getApiKey()).thenReturn("key");
    when(this.config.getSite()).thenReturn("datadoghq.eu");
    when(this.config.getEnv()).thenReturn("prod");
    when(this.config.getServiceName()).thenReturn("service");
    when(this.config.getVersion()).thenReturn("1.0");
    when(this.config.isFeatureFlaggingProviderEnabled()).thenReturn(true);
    when(this.config.getFeatureFlaggingConfigurationSource())
        .thenReturn(FeatureFlaggingSource.AGENTLESS);
    when(this.config.isDebugEnabled()).thenReturn(true);

    assertEquals("key", this.backend.setting("api-key"));
    assertEquals("datadoghq.eu", this.backend.setting("site"));
    assertEquals("prod", this.backend.setting("env"));
    assertEquals("service", this.backend.setting("service"));
    assertEquals("1.0", this.backend.setting("version"));
    assertEquals("true", this.backend.setting(FEATURE_FLAGS_ENABLED));
    assertEquals("agentless", this.backend.setting(FEATURE_FLAGS_CONFIGURATION_SOURCE));
    assertEquals("true", this.backend.setting("trace.debug"));
  }

  @TableTest({
    "Scenario                | Key                                                                     | Setting                                                              | Value               | Default ",
    "agentless base URL      | DD_FEATURE_FLAGS_CONFIGURATION_SOURCE_AGENTLESS_BASE_URL                | feature.flags.configuration.source.agentless.base.url                | https://cdn.example |         ",
    "agentless poll interval | DD_FEATURE_FLAGS_CONFIGURATION_SOURCE_AGENTLESS_POLL_INTERVAL_SECONDS   | feature.flags.configuration.source.agentless.poll.interval.seconds   | 60                  | 30      ",
    "agentless timeout       | DD_FEATURE_FLAGS_CONFIGURATION_SOURCE_AGENTLESS_REQUEST_TIMEOUT_SECONDS | feature.flags.configuration.source.agentless.request.timeout.seconds | 2                   | 5       ",
    "exposures logging       | DD_FEATURE_FLAGS_EXPOSURES_DATADOG_LOGGING_ENABLED                      | feature.flags.exposures.datadog.logging.enabled                      | false               | true    ",
    "per-subject opt-out     | DD_FEATURE_FLAGS_EVALUATION_TELEMETRY_PER_SUBJECT_OPT_OUT_ENABLED       | feature.flags.evaluation.telemetry.per.subject.opt.out.enabled       | true                | false   ",
    "experimentation opt-out | DD_FEATURE_FLAGS_EXPERIMENTATION_OPT_OUT_MODE                           | feature.flags.experimentation.opt.out.mode                           | immediate           | disabled",
    "span enrichment         | DD_EXPERIMENTAL_FLAGGING_PROVIDER_SPAN_ENRICHMENT_ENABLED               | experimental.flagging.provider.span.enrichment.enabled               | true                | false   ",
    "evaluation counts       | DD_FLAGGING_EVALUATION_COUNTS_ENABLED                                   | flagging.evaluation.counts.enabled                                   | false               | true    "
  })
  void forwardsTheFeatureFlagsSettings(
      final String key, final String setting, final String value, final String defaultValue) {
    final FeatureFlagsBackend backend =
        new FeatureFlagsBackend(
            this.sco,
            this.config,
            TestConfigs.create(FEATURE_FLAGGING_CONFIG_DESC, key, value),
            this.eventProxy,
            this.spanEnrichmentWriter,
            this.metrics,
            null);

    assertEquals(value, backend.setting(setting));
    assertEquals(
        defaultValue, this.backend.setting(setting), "an unset setting reads as its default");
  }

  @Test
  void leavesUnknownSettingsToTheSdk() {
    assertNull(this.backend.setting("feature.flags.unknown"));
  }

  @TableTest({
    "Scenario                                | Service | Tags                          | Span tags              | Mapping               | Rule  | Expected  ",
    "DD_SERVICE only                         | svc     |                               |                        |                       |       | svc       ",
    "DD_TAGS service without a name          |         | 'service:tagged-svc,team:ffe' |                        |                       |       | tagged-svc",
    "DD_SERVICE beats DD_TAGS                | svc     | service:tagged-svc            |                        |                       |       | svc       ",
    "span tags beat DD_SERVICE               | svc     |                               | service:span-svc       |                       |       | span-svc  ",
    "tag interceptor off keeps a name        | svc     |                               | service:span-svc       |                       | false | svc       ",
    "mapping of another service              | svc     |                               |                        | other-svc:mapped-svc  |       | svc       ",
    "mapping of DD_SERVICE                   | svc     |                               |                        | svc:mapped-svc        |       | mapped-svc",
    "mapping of a DD_TAGS service            |         | service:tagged-svc            |                        | tagged-svc:mapped-svc |       | mapped-svc",
    "service.name span tag beats DD_SERVICE  | svc     |                               | service.name:alias-svc |                       |       | alias-svc ",
    "service.name in DD_TAGS with DD_SERVICE | svc     | service.name:alias-svc        |                        |                       |       | alias-svc ",
    "mapping of a service.name span tag      | svc     |                               | service.name:alias-svc | alias-svc:mapped-svc  |       | mapped-svc"
  })
  void resolvesTheServiceOfTheTracerSpans(
      final String service,
      final String tags,
      final String spanTags,
      final String mapping,
      final String rule,
      final String expected) {
    if (service != null) {
      WithConfigExtension.injectEnvConfig("SERVICE", service);
    }
    if (tags != null) {
      WithConfigExtension.injectEnvConfig("TAGS", tags);
    }
    if (spanTags != null) {
      WithConfigExtension.injectEnvConfig("TRACE_SPAN_TAGS", spanTags);
    }
    if (mapping != null) {
      WithConfigExtension.injectEnvConfig("SERVICE_MAPPING", mapping);
    }
    if (rule != null) {
      WithConfigExtension.injectEnvConfig("TRACE_SERVICENAMETAGINTERCEPTOR_ENABLED", rule);
    }
    final FeatureFlagsBackend backend =
        new FeatureFlagsBackend(
            this.sco,
            Config.get(),
            this.featureFlagging,
            this.eventProxy,
            this.spanEnrichmentWriter,
            this.metrics,
            null);

    assertEquals(expected, backend.setting("service"));
    // A tracer with the same configuration gives its spans the same service.
    final CoreTracer tracer =
        CoreTracer.builder().config(Config.get()).writer(new ListWriter()).build();
    try {
      final AgentSpan span = tracer.startSpan("test", "operation");
      span.finish();
      assertEquals(expected, span.getServiceName());
    } finally {
      tracer.close();
    }
  }

  @TableTest({
    "Scenario                       | Property  | Environment   | Expected     ",
    "blank property masks env       | ' '       | remote_config | agentless    ",
    "property overrides environment | agentless | remote_config | agentless    ",
    "environment selects source     |           | remote_config | remote_config"
  })
  void exposesTheResolvedConfigurationSource(
      final String property, final String environment, final String expected) {
    if (property != null) {
      WithConfigExtension.injectSysConfig(FEATURE_FLAGS_CONFIGURATION_SOURCE, property);
    }
    WithConfigExtension.injectEnvConfig("FEATURE_FLAGS_CONFIGURATION_SOURCE", environment);
    final Config config = Config.get();
    when(this.config.getFeatureFlaggingConfigurationSource())
        .thenReturn(config.getFeatureFlaggingConfigurationSource());
    when(this.config.isFeatureFlaggingProviderEnabled())
        .thenReturn(config.isFeatureFlaggingProviderEnabled());

    assertEquals(expected, this.backend.setting(FEATURE_FLAGS_CONFIGURATION_SOURCE));
    assertEquals("true", this.backend.setting(FEATURE_FLAGS_ENABLED));
  }

  @TableTest({
    "Scenario               | Source        | RC enabled | Registers",
    "remote config source   | REMOTE_CONFIG | true       | true     ",
    "remote config disabled | REMOTE_CONFIG | false      | false    ",
    "agentless source       | AGENTLESS     | true       | false    "
  })
  void startRegistersRemoteConfigOnlyWhenItIsTheSource(
      final FeatureFlaggingSource source, final boolean rcEnabled, final boolean registers) {
    final ConfigurationPoller poller = mock(ConfigurationPoller.class);
    when(this.sco.configurationPoller(this.config)).thenReturn(poller);
    when(this.config.getFeatureFlaggingConfigurationSource()).thenReturn(source);
    when(this.sco.remoteConfig())
        .thenReturn(
            TestConfigs.create(
                REMOTE_CONFIG_CONFIG_DESC,
                "DD_REMOTE_CONFIGURATION_ENABLED",
                Boolean.toString(rcEnabled)));

    this.backend.start();

    verify(poller, times(registers ? 1 : 0)).addCapabilities(anyLong());
  }

  @TableTest({
    "Scenario                  | Source        | API key",
    "agentless with API key    | AGENTLESS     | key    ",
    "agentless without API key | AGENTLESS     |        ",
    "remote config             | REMOTE_CONFIG | key    "
  })
  void createsTheBackendFromTheAgentConfiguration(
      final FeatureFlaggingSource source, final String apiKey) {
    when(this.config.getFeatureFlaggingConfigurationSource()).thenReturn(source);
    when(this.config.getApiKey()).thenReturn(apiKey);

    final FeatureFlagsBackend created =
        new FeatureFlagsBackend(this.sco, this.config, this.featureFlagging, null);

    assertEquals(apiKey, created.setting("api-key"));
  }

  @Test
  void keepsTheEventProxyAvailableWithABlankApiKey() {
    when(this.config.getFeatureFlaggingConfigurationSource())
        .thenReturn(FeatureFlaggingSource.AGENTLESS);
    when(this.config.getApiKey()).thenReturn(" \t ");
    when(this.sco.featuresDiscovery(this.config)).thenReturn(mock(DDAgentFeaturesDiscovery.class));

    final FeatureFlagsBackend created =
        new FeatureFlagsBackend(this.sco, this.config, this.featureFlagging, null);

    assertTrue(
        created.isEventProxyAvailable(),
        "the proxy stays available for recovery when direct intake has no usable API key");
  }

  @Test
  void runsTheFirstShutdownSubscriptionActionOnce() {
    final AtomicInteger firstSubscriptions = new AtomicInteger();
    final FeatureFlagsBackend backend =
        new FeatureFlagsBackend(
            this.sco,
            this.config,
            this.featureFlagging,
            this.eventProxy,
            this.spanEnrichmentWriter,
            this.metrics,
            firstSubscriptions::incrementAndGet);

    backend.subscribeShutdown(() -> {});
    backend.subscribeShutdown(() -> {});

    assertEquals(1, firstSubscriptions.get());
  }

  @Test
  void closeNotifiesTheShutdownListenersBeforeReleasingResources() throws Exception {
    final List<String> calls = new CopyOnWriteArrayList<>();
    this.backend.subscribeShutdown(() -> calls.add("first"));
    this.backend.subscribeShutdown(() -> {
      throw new IllegalStateException("failing listener");
    });
    final AutoCloseable unregistered =
        this.backend.subscribeShutdown(() -> calls.add("unregistered"));
    this.backend.subscribeShutdown(() -> calls.add("last"));
    unregistered.close();

    this.backend.close();
    this.backend.close();

    assertEquals(asList("first", "last"), calls);
  }

  @Test
  void closeWithoutRemoteConfigClearsSpanEnrichment() {
    this.backend.enrichSerialId(1, false, null);

    this.backend.close();

    verify(this.sco, never()).configurationPoller(any());
    assertTrue(this.spanEnrichmentWriter.states().isEmpty());
  }

  @Test
  void sharesOneRemoteConfigServiceAcrossSubscriptions() {
    final ConfigurationPoller poller = mock(ConfigurationPoller.class);
    when(this.sco.configurationPoller(this.config)).thenReturn(poller);

    this.backend.subscribeRemoteConfig(content -> {});
    this.backend.subscribeRemoteConfig(content -> {});

    verify(this.sco, times(1)).configurationPoller(this.config);
    verify(poller, times(1)).addCapabilities(anyLong());
  }

  @Test
  void failsToSubscribeWithoutRemoteConfig() {
    assertThrows(
        IllegalStateException.class, () -> this.backend.subscribeRemoteConfig(content -> {}));
  }

  @Test
  void closeUnsubscribesRemoteConfigAndClearsSpanEnrichment() {
    final ConfigurationPoller poller = mock(ConfigurationPoller.class);
    when(this.sco.configurationPoller(this.config)).thenReturn(poller);
    this.backend.subscribeRemoteConfig(content -> {});
    this.backend.enrichSerialId(1, false, null);

    this.backend.close();

    verify(poller).removeListeners(Product.FFE_FLAGS);
    assertTrue(this.spanEnrichmentWriter.states().isEmpty());
  }

  @Test
  void delegatesEventsMetricsAndSpanEnrichment() throws Exception {
    final byte[] payload = "{}".getBytes(UTF_8);
    when(this.eventProxy.isAvailable()).thenReturn(true);
    when(this.eventProxy.post("exposures", payload)).thenReturn(true);

    assertTrue(this.backend.isEventProxyAvailable());
    assertTrue(this.backend.postEvent("exposures", payload));
    this.backend.count("flagevaluation.rows.dropped", 3, "closed");
    this.backend.count("flagevaluation.payload.splits", 1, null);
    this.backend.enrichSerialId(42, true, "user");
    this.backend.enrichRuntimeDefault("flag", "default");

    verify(this.metrics).count("flagevaluation.rows.dropped", 3, "reason:closed");
    verify(this.metrics).count("flagevaluation.payload.splits", 1, null);
    final SpanEnrichmentAccumulator state = this.spanEnrichmentWriter.states().peek(this.root);
    assertNotNull(state);
    assertTrue(state.hasData());
  }
}
