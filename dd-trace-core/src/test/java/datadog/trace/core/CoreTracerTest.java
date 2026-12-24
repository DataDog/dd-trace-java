package datadog.trace.core;

import static datadog.communication.ddagent.AgentShutdown.Phase.TELEMETRY;
import static datadog.trace.api.config.TracerConfig.TRACE_LAMBDA_SNAPSTART_CLOCK_RESYNC_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentPropagation.DSM_CONCERN;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import datadog.communication.ddagent.DDAgentFeaturesDiscovery;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.context.propagation.Propagator;
import datadog.context.propagation.Propagators;
import datadog.environment.JavaVirtualMachine;
import datadog.metrics.api.Monitoring;
import datadog.remoteconfig.ConfigurationPoller;
import datadog.remoteconfig.Product;
import datadog.remoteconfig.state.ParsedConfigKey;
import datadog.remoteconfig.state.ProductListener;
import datadog.trace.api.Config;
import datadog.trace.api.DDTags;
import datadog.trace.api.EndpointTracker;
import datadog.trace.api.config.GeneralConfig;
import datadog.trace.api.config.TracerConfig;
import datadog.trace.api.profiling.Timer.TimerType;
import datadog.trace.api.profiling.Timing;
import datadog.trace.api.remoteconfig.ServiceNameCollector;
import datadog.trace.api.sampling.PrioritySampling;
import datadog.trace.api.time.ControllableTimeSource;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import datadog.trace.bootstrap.instrumentation.api.ServiceNameSources;
import datadog.trace.common.sampling.AllSampler;
import datadog.trace.common.sampling.RateByServiceTraceSampler;
import datadog.trace.common.writer.DDAgentWriter;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.common.writer.LoggingWriter;
import datadog.trace.core.CoreTracer.ConfigSnapshot;
import datadog.trace.core.datastreams.DataStreamsMonitoring;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.core.monitor.TracerHealthMetrics;
import datadog.trace.core.tagprocessor.TagsPostProcessorFactory;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;
import org.tabletest.junit.TableTest;

@Timeout(value = 10, unit = TimeUnit.SECONDS)
public class CoreTracerTest extends DDCoreJavaSpecification {

  private static final String FAKE_ENGINE = "fake-engine";

  @BeforeAll
  static void checkJvm() {
    assumeFalse(
        JavaVirtualMachine.isOracleJDK8(),
        "Oracle JDK 1.8 did not merge the fix in JDK-8058322, leading to the JVM failing to"
            + " correctly extract method parameters without args, when the code is compiled on a"
            + " later JDK (targeting 8). This can manifest when creating mocks.");
  }

  @Test
  void verifyDefaultsOnTracer() {
    CoreTracer tracer = CoreTracer.builder().build();
    try {
      assertFalse(tracer.serviceName.isEmpty());
      assertInstanceOf(RateByServiceTraceSampler.class, tracer.initialSampler);
      assertInstanceOf(DDAgentWriter.class, tracer.writer);
    } finally {
      tracer.close();
    }
  }

  private static final long SNAPSTART_CONSTRUCTION_TIME_NANOS = TimeUnit.SECONDS.toNanos(1000);

  @Test
  void
      getTimeWithNanoTicks_whenNanoTicksStaleAfterSimulatedRestore_thenTimestampStaysAnchoredToConstructionTime() {
    // Characterizes the AWS Lambda SnapStart bug this fix addresses: System.nanoTime() does not
    // accumulate the frozen checkpoint/restore duration, so the nanoTicks a span is timestamped
    // with right after restore is (almost) unchanged from construction (snapshot creation) time,
    // even though wall-clock time has moved on by hours. Without a resync, span timestamps
    // computed from that near-frozen nanoTicks stay anchored to construction time.
    SnapStartTimeSource timeSource = new SnapStartTimeSource(SNAPSTART_CONSTRUCTION_TIME_NANOS);
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).timeSource(timeSource).build();
    try {
      long constructionTimeNanoTicks = timeSource.getNanoTicks();

      // The restore happens much later: wall-clock jumps forward by 2 hours, but nanoTicks - tied
      // to monotonic JVM uptime, which does not advance while the snapshot is frozen - does not.
      timeSource.simulateSnapStartRestore(TimeUnit.HOURS.toNanos(2));

      assertEquals(
          SNAPSTART_CONSTRUCTION_TIME_NANOS,
          tracer.getTimeWithNanoTicks(constructionTimeNanoTicks));
    } finally {
      tracer.close();
    }
  }

  @Test
  @WithConfig(key = TRACE_LAMBDA_SNAPSTART_CLOCK_RESYNC_ENABLED, value = "true")
  void
      maybeResyncClockForLambdaInvocation_whenEnabledAndCalledAfterSimulatedRestore_thenTimestampReflectsPostRestoreTime() {
    SnapStartTimeSource timeSource = new SnapStartTimeSource(SNAPSTART_CONSTRUCTION_TIME_NANOS);
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).timeSource(timeSource).build();
    try {
      // The restore happens: wall-clock jumps forward by 2 hours, nanoTicks barely moves.
      timeSource.simulateSnapStartRestore(TimeUnit.HOURS.toNanos(2));
      long postRestoreNanos = timeSource.getCurrentTimeNanos();

      tracer.maybeResyncClockForLambdaInvocation();

      // A span timestamped with the near-frozen, post-restore nanoTicks reading now reflects the
      // real post-restore time, not the stale construction-time anchor - proving the resync
      // actually corrected counterDrift rather than the assertion just re-deriving the same
      // reading.
      assertEquals(postRestoreNanos, tracer.getTimeWithNanoTicks(timeSource.getNanoTicks()));
    } finally {
      tracer.close();
    }
  }

  @Test
  @WithConfig(key = TRACE_LAMBDA_SNAPSTART_CLOCK_RESYNC_ENABLED, value = "true")
  void notifyLambdaStart_whenExplicitlyEnabled_thenResyncsClockToCurrentTime() {
    // notifyLambdaStart runs once per Lambda invocation, before any span for that invocation is
    // created - the actual trigger point for the resync in production, not just the extracted
    // maybeResyncClockForLambdaInvocation() logic exercised directly above.
    SnapStartTimeSource timeSource = new SnapStartTimeSource(SNAPSTART_CONSTRUCTION_TIME_NANOS);
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).timeSource(timeSource).build();
    try {
      timeSource.simulateSnapStartRestore(TimeUnit.HOURS.toNanos(2));
      long postRestoreNanos = timeSource.getCurrentTimeNanos();

      tracer.notifyLambdaStart(new Object(), "lambda-request-123");

      // Same near-frozen-nanoTicks check as above: proves notifyLambdaStart's resync corrected
      // the drift, rather than the assertion re-deriving the answer independently.
      assertEquals(postRestoreNanos, tracer.getTimeWithNanoTicks(timeSource.getNanoTicks()));
    } finally {
      tracer.close();
    }
  }

  @Test
  @WithConfig(key = TRACE_LAMBDA_SNAPSTART_CLOCK_RESYNC_ENABLED, value = "true")
  void notifyLambdaRequestStartResyncsTheClockBeforeHelperSpanCreation() {
    SnapStartTimeSource timeSource = new SnapStartTimeSource(SNAPSTART_CONSTRUCTION_TIME_NANOS);
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).timeSource(timeSource).build();
    try {
      timeSource.simulateSnapStartRestore(TimeUnit.HOURS.toNanos(2));
      long postRestoreNanos = timeSource.getCurrentTimeNanos();

      tracer.notifyLambdaRequestStart(new Object());

      assertEquals(postRestoreNanos, tracer.getTimeWithNanoTicks(timeSource.getNanoTicks()));
    } finally {
      tracer.close();
    }
  }

  @Test
  void
      notifyLambdaStart_whenResyncDefaultsToDisabled_thenTimestampStaysAnchoredToConstructionTime() {
    SnapStartTimeSource timeSource = new SnapStartTimeSource(SNAPSTART_CONSTRUCTION_TIME_NANOS);
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).timeSource(timeSource).build();
    try {
      long constructionTimeNanoTicks = timeSource.getNanoTicks();
      timeSource.simulateSnapStartRestore(TimeUnit.HOURS.toNanos(2));

      // No @WithConfig override here - this is an opt-in feature, off by default.
      tracer.notifyLambdaStart(new Object(), "lambda-request-123");

      assertEquals(
          SNAPSTART_CONSTRUCTION_TIME_NANOS,
          tracer.getTimeWithNanoTicks(constructionTimeNanoTicks));
    } finally {
      tracer.close();
    }
  }

  /**
   * A {@link datadog.trace.api.time.TimeSource} that decouples wall-clock time from nanoTicks, to
   * simulate an AWS Lambda SnapStart checkpoint/restore: while frozen, monotonic nanoTicks do not
   * advance but wall-clock time does. {@link ControllableTimeSource} can't simulate this because it
   * derives both from the same underlying counter.
   */
  private static final class SnapStartTimeSource implements datadog.trace.api.time.TimeSource {
    private final long nanoTicks;
    private long currentTimeNanos;

    SnapStartTimeSource(long initialNanos) {
      this.nanoTicks = initialNanos;
      this.currentTimeNanos = initialNanos;
    }

    void simulateSnapStartRestore(long wallClockJumpNanos) {
      currentTimeNanos += wallClockJumpNanos;
    }

    @Override
    public long getNanoTicks() {
      return nanoTicks;
    }

    @Override
    public long getCurrentTimeMillis() {
      return TimeUnit.NANOSECONDS.toMillis(currentTimeNanos);
    }

    @Override
    public long getCurrentTimeMicros() {
      return TimeUnit.NANOSECONDS.toMicros(currentTimeNanos);
    }

    @Override
    public long getCurrentTimeNanos() {
      return currentTimeNanos;
    }
  }

  @Test
  @WithConfig(key = TracerConfig.PRIORITY_SAMPLING, value = "false")
  void verifyOverridingSampler() {
    CoreTracer tracer = tracerBuilder().build();
    try {
      assertInstanceOf(AllSampler.class, tracer.initialSampler);
    } finally {
      tracer.close();
    }
  }

  @Test
  @WithConfig(key = GeneralConfig.HEALTH_METRICS_ENABLED, value = "false")
  void healthMetricsAreNoOpWhenNoSinkIsEnabled() {
    CoreTracer tracer = tracerBuilder().build();
    try {
      assertSame(HealthMetrics.NO_OP, tracer.healthMetrics);
    } finally {
      tracer.close();
    }
  }

  // the cases with the OTel SDK self-monitoring sink are in CoreTracerOtelHealthMetricsForkedTest
  @Test
  void healthMetricsAreTheDatadogSinkWhenOnlyItIsEnabled() {
    CoreTracer tracer = tracerBuilder().build();
    try {
      assertInstanceOf(TracerHealthMetrics.class, tracer.healthMetrics);
    } finally {
      tracer.close();
    }
  }

  @Test
  @WithConfig(key = TracerConfig.WRITER_TYPE, value = "LoggingWriter")
  void verifyOverridingWriter() {
    CoreTracer tracer = tracerBuilder().build();
    try {
      assertInstanceOf(LoggingWriter.class, tracer.writer);
    } finally {
      tracer.close();
    }
  }

  @Test
  @WithConfig(key = TracerConfig.AGENT_UNIX_DOMAIN_SOCKET, value = "asdf")
  void verifyUdsWindows() {
    String originalOsName = System.getProperty("os.name");
    try {
      System.setProperty("os.name", "Windows ME");
      assertEquals("asdf", Config.get().getAgentUnixDomainSocket());
    } finally {
      if (originalOsName != null) {
        System.setProperty("os.name", originalOsName);
      } else {
        System.clearProperty("os.name");
      }
    }
  }

  @TableTest({
    "scenario       | mapString             | map         ",
    "duplicate keys | a:one, a:two, a:three | [a: three]  ",
    "empty value    | a:b,c:d,e:            | [a: b, c: d]"
  })
  void verifyMappingConfigsOnTracer(String scenario, String mapString, Map<String, String> map) {
    injectSysConfig(TracerConfig.SERVICE_MAPPING, mapString);
    injectSysConfig(TracerConfig.SPAN_TAGS, mapString);
    injectSysConfig(TracerConfig.HEADER_TAGS, mapString);
    CoreTracer tracer = tracerBuilder().build();
    try {
      ConfigSnapshot config = tracer.captureTraceConfig();
      assertEquals(map, config.mergedTracerTags);
      assertEquals(map, config.getServiceMapping());
    } finally {
      tracer.close();
    }
  }

  @TableTest({
    "scenario       | mapString             | map         ",
    "duplicate keys | a:one, a:two, a:three | [a: three]  ",
    "empty value    | a:b,c:d,e:            | [a: b, c: d]"
  })
  void verifyBaggageMappingConfigsOnTracer(
      String scenario, String mapString, Map<String, String> map) {
    injectSysConfig(TracerConfig.BAGGAGE_MAPPING, mapString);
    CoreTracer tracer = tracerBuilder().build();
    try {
      assertEquals(map, tracer.captureTraceConfig().getBaggageMapping());
    } finally {
      tracer.close();
    }
  }

  @Test
  @WithConfig(key = "agent.host", value = "somethingelse")
  void verifyOverridingHost() {
    assertEquals("somethingelse", Config.get().getAgentHost());
  }

  @TableTest({
    "scenario   | key              | value",
    "agent port | agent.port       | 777  ",
    "trace port | trace.agent.port | 9999 "
  })
  void verifyOverridingPort(String key, String value) {
    injectSysConfig(key, value);
    assertEquals(Integer.valueOf(value), Config.get().getAgentPort());
  }

  @Test
  @WithConfig(key = "writer.type", value = "LoggingWriter")
  void writerIsLoggingWriterWhenPropertySet() {
    CoreTracer tracer = tracerBuilder().build();
    try {
      assertInstanceOf(LoggingWriter.class, tracer.writer);
    } finally {
      tracer.close();
    }
  }

  @TableTest({
    "scenario       | key               | value",
    "priority true  | priority.sampling | true ",
    "priority false | priority.sampling | false"
  })
  void sharesTraceCountWithDDApiWithKeyValue(String key, String value) {
    injectSysConfig(key, value);
    CoreTracer tracer = tracerBuilder().build();
    try {
      assertInstanceOf(DDAgentWriter.class, tracer.writer);
    } finally {
      tracer.close();
    }
  }

  @Test
  void rootTagsAppliedOnlyToRootSpans() {
    Map<String, Object> localRootSpanTags = new LinkedHashMap<>();
    localRootSpanTags.put("only_root", "value");
    CoreTracer tracer = tracerBuilder().localRootSpanTags(localRootSpanTags).build();
    AgentSpan root = tracer.buildSpan("datadog", "my_root").start();
    AgentSpan child = tracer.buildSpan("datadog", "my_child").asChildOf(root.spanContext()).start();
    try {
      assertTrue(root.getTags().containsKey("only_root"));
      assertFalse(child.getTags().containsKey("only_root"));
    } finally {
      child.finish();
      root.finish();
      tracer.close();
    }
  }

  @Test
  void profilingContextEngineTagStampedWhenTheIntegrationIsAlreadyAvailable() {
    CoreTracer tracer =
        tracerBuilder().profilingContextIntegration(new FakeContextIntegration()).build();
    AgentSpan root = tracer.buildSpan("datadog", "my_root").start();
    try {
      assertEquals(FAKE_ENGINE, root.getTags().get(DDTags.PROFILING_CONTEXT_ENGINE));
    } finally {
      root.finish();
      tracer.close();
    }
  }

  @Test
  void profilingContextEngineTagWithheldUntilTheIntegrationBecomesAvailable() {
    FakeContextIntegration integration = new FakeContextIntegration();
    integration.deferAvailability = true;
    CoreTracer tracer = tracerBuilder().profilingContextIntegration(integration).build();
    try {
      AgentSpan beforeSwap = tracer.buildSpan("datadog", "before").start();
      assertFalse(beforeSwap.getTags().containsKey(DDTags.PROFILING_CONTEXT_ENGINE));
      beforeSwap.finish();

      integration.becomeAvailable();

      AgentSpan afterSwap = tracer.buildSpan("datadog", "after").start();
      assertEquals(FAKE_ENGINE, afterSwap.getTags().get(DDTags.PROFILING_CONTEXT_ENGINE));
      afterSwap.finish();
    } finally {
      tracer.close();
    }
  }

  /**
   * Pins the needsIntercept half of the {@code LocalRootSpanTags} swap: {@code
   * stampProfilingContextEngine()} recomputes {@code tagInterceptor.needsIntercept()} on the frozen
   * tag map, so a root span started after the swap must apply interception rules (here, {@code
   * trace.split-by-tags}) to the newly-stamped {@code _dd.profiling.ctx} tag exactly like any other
   * tag present at span-start time, while one started before the swap must not.
   */
  @Test
  @WithConfig(key = TracerConfig.SPLIT_BY_TAGS, value = DDTags.PROFILING_CONTEXT_ENGINE)
  void needsInterceptRecomputationAppliesSplitByTagsOnceProfilingContextEngineTagIsStamped() {
    FakeContextIntegration integration = new FakeContextIntegration();
    integration.deferAvailability = true;
    CoreTracer tracer = tracerBuilder().profilingContextIntegration(integration).build();
    try {
      DDSpan beforeSwap = (DDSpan) tracer.buildSpan("datadog", "before").start();
      assertNotEquals(FAKE_ENGINE, beforeSwap.getServiceName());
      beforeSwap.finish();

      integration.becomeAvailable();

      DDSpan afterSwap = (DDSpan) tracer.buildSpan("datadog", "after").start();
      assertEquals(FAKE_ENGINE, afterSwap.getServiceName());
      afterSwap.finish();
    } finally {
      tracer.close();
    }
  }

  @Test
  void prioritySamplingWhenSpanFinishes() throws Exception {
    ListWriter writer = new ListWriter();
    CoreTracer tracer = tracerBuilder().writer(writer).build();
    try {
      DDSpan span = (DDSpan) tracer.buildSpan("datadog", "operation").start();
      span.finish();
      writer.waitForTraces(1);
      assertEquals(PrioritySampling.SAMPLER_KEEP, (int) span.getSamplingPriority());
    } finally {
      tracer.close();
    }
  }

  @Test
  void prioritySamplingSetWhenChildSpanComplete() throws Exception {
    ListWriter writer = new ListWriter();
    CoreTracer tracer = tracerBuilder().writer(writer).build();
    try {
      DDSpan root = (DDSpan) tracer.buildSpan("datadog", "operation").start();
      DDSpan child =
          (DDSpan) tracer.buildSpan("datadog", "my_child").asChildOf(root.spanContext()).start();
      root.finish();

      assertNull(root.getSamplingPriority());

      child.finish();
      writer.waitForTraces(1);

      assertEquals(PrioritySampling.SAMPLER_KEEP, (int) root.getSamplingPriority());
      assertEquals(root.getSamplingPriority(), child.getSamplingPriority());
    } finally {
      tracer.close();
    }
  }

  @Test
  void verifyConfigurationPolling() throws Exception {
    ParsedConfigKey key = ParsedConfigKey.parse("datadog/2/APM_TRACING/config_overrides/config");
    ConfigurationPoller poller = mock(ConfigurationPoller.class);
    SharedCommunicationObjects sco = createScoWithPoller(poller);

    ProductListener[] capturedUpdater = {null};
    doAnswer(
            inv -> {
              capturedUpdater[0] = inv.getArgument(1, ProductListener.class);
              return null;
            })
        .when(poller)
        .addListener(eq(Product.APM_TRACING), any(ProductListener.class));

    CoreTracer tracer =
        CoreTracer.builder().sharedCommunicationObjects(sco).pollForTracingConfiguration().build();
    unclosedTracers.add(tracer);

    try {
      verify(poller).addListener(eq(Product.APM_TRACING), any(ProductListener.class));
      assertNotNull(capturedUpdater[0]);
      assertEquals(Collections.emptyMap(), tracer.captureTraceConfig().getServiceMapping());
      assertEquals(Collections.emptyMap(), tracer.captureTraceConfig().getRequestHeaderTags());
      assertEquals(Collections.emptyMap(), tracer.captureTraceConfig().getResponseHeaderTags());
      assertNull(tracer.captureTraceConfig().getTraceSampleRate());

      String json =
          "{\n"
              + "  \"lib_config\":\n"
              + "  {\n"
              + "    \"tracing_service_mapping\":\n"
              + "    [{\n"
              + "       \"from_key\": \"foobar\",\n"
              + "       \"to_name\": \"bar\"\n"
              + "    }, {\n"
              + "       \"from_key\": \"snafu\",\n"
              + "       \"to_name\": \"foo\"\n"
              + "    }]\n"
              + "    ,\n"
              + "    \"tracing_header_tags\":\n"
              + "    [{\n"
              + "       \"header\": \"Cookie\",\n"
              + "       \"tag_name\": \"\"\n"
              + "    }, {\n"
              + "       \"header\": \"Referer\",\n"
              + "       \"tag_name\": \"http.referer\"\n"
              + "    }, {\n"
              + "       \"header\": \"  Some.Header  \",\n"
              + "       \"tag_name\": \"\"\n"
              + "    }, {\n"
              + "       \"header\": \"C!!!ont_____ent----tYp!/!e\",\n"
              + "       \"tag_name\": \"\"\n"
              + "    }, {\n"
              + "       \"header\": \"this.header\",\n"
              + "       \"tag_name\": \"whatever.the.user.wants.this.header\"\n"
              + "    }]\n"
              + "    ,\n"
              + "    \"tracing_sampling_rate\": 0.5\n"
              + "  }\n"
              + "}";

      capturedUpdater[0].accept(key, json.getBytes(StandardCharsets.UTF_8), null);
      capturedUpdater[0].commit(null);

      Map<String, String> expectedServiceMapping = buildStringMap("foobar", "bar", "snafu", "foo");
      assertEquals(expectedServiceMapping, tracer.captureTraceConfig().getServiceMapping());

      Map<String, String> expectedRequestHeaderTags =
          buildStringMap(
              "cookie", "http.request.headers.cookie",
              "referer", "http.referer",
              "some.header", "http.request.headers.some_header",
              "c!!!ont_____ent----typ!/!e", "http.request.headers.c___ont_____ent----typ_/_e",
              "this.header", "whatever.the.user.wants.this.header");
      assertEquals(expectedRequestHeaderTags, tracer.captureTraceConfig().getRequestHeaderTags());

      Map<String, String> expectedResponseHeaderTags =
          buildStringMap(
              "cookie", "http.response.headers.cookie",
              "referer", "http.referer",
              "some.header", "http.response.headers.some_header",
              "c!!!ont_____ent----typ!/!e", "http.response.headers.c___ont_____ent----typ_/_e",
              "this.header", "whatever.the.user.wants.this.header");
      assertEquals(expectedResponseHeaderTags, tracer.captureTraceConfig().getResponseHeaderTags());

      assertEquals(0.5, tracer.captureTraceConfig().getTraceSampleRate(), 0.0001);

      capturedUpdater[0].remove(key, null);
      capturedUpdater[0].commit(null);

      assertEquals(Collections.emptyMap(), tracer.captureTraceConfig().getServiceMapping());
      assertEquals(Collections.emptyMap(), tracer.captureTraceConfig().getRequestHeaderTags());
      assertEquals(Collections.emptyMap(), tracer.captureTraceConfig().getResponseHeaderTags());
      assertNull(tracer.captureTraceConfig().getTraceSampleRate());
    } finally {
      tracer.close();
    }
  }

  @TableTest({
    "scenario      | json                                                               | expectedValue     ",
    "a:b c:d e:f   | '{\"lib_config\":{\"tracing_tags\": [\"a:b\", \"c:d\", \"e:f\"]}}' | [a: b, c: d, e: f]",
    "empty and c:d | '{\"lib_config\":{\"tracing_tags\": [\"\", \"c:d\", \"\"]}}'       | [c: d]            ",
    ":b c: e:f     | '{\"lib_config\":{\"tracing_tags\": [\":b\", \"c:\", \"e:f\"]}}'   | [e: f]            ",
    ": c: e:f      | '{\"lib_config\":{\"tracing_tags\": [\":\", \"c:\", \"e:f\"]}}'    | [e: f]            ",
    ": c: empty    | '{\"lib_config\":{\"tracing_tags\": [\":\", \"c:\", \"\"]}}'       | [:]               ",
    "empty array   | '{\"lib_config\":{\"tracing_tags\": []}}'                          | [:]               "
  })
  void verifyConfigurationPollingWithCustomTags(
      String scenario, String json, Map<String, String> expectedValue) throws Exception {
    ParsedConfigKey key = ParsedConfigKey.parse("datadog/2/APM_TRACING/config_overrides/config");
    ConfigurationPoller poller = mock(ConfigurationPoller.class);
    SharedCommunicationObjects sco = createScoWithPoller(poller);

    ProductListener[] capturedUpdater = {null};
    doAnswer(
            inv -> {
              capturedUpdater[0] = inv.getArgument(1, ProductListener.class);
              return null;
            })
        .when(poller)
        .addListener(eq(Product.APM_TRACING), any(ProductListener.class));

    CoreTracer tracer =
        CoreTracer.builder().sharedCommunicationObjects(sco).pollForTracingConfiguration().build();
    unclosedTracers.add(tracer);

    try {
      verify(poller).addListener(eq(Product.APM_TRACING), any(ProductListener.class));
      assertNotNull(capturedUpdater[0]);
      assertEquals(Collections.emptyMap(), tracer.captureTraceConfig().getTracingTags());

      capturedUpdater[0].accept(key, json.getBytes(StandardCharsets.UTF_8), null);
      capturedUpdater[0].commit(null);

      ConfigSnapshot config = tracer.captureTraceConfig();
      assertEquals(expectedValue, config.getTracingTags());
      assertEquals(expectedValue, config.mergedTracerTags);

      capturedUpdater[0].remove(key, null);
      capturedUpdater[0].commit(null);

      assertEquals(Collections.emptyMap(), tracer.captureTraceConfig().getTracingTags());
    } finally {
      tracer.close();
    }
  }

  /**
   * Remote config can enable Data Streams Monitoring without changing the tracing tags; the tags
   * every span starts with must still pick up (and later drop) {@code _dd.dsm.enabled}.
   */
  @Test
  void remoteConfigDataStreamsToggleUpdatesTracerTags() throws Exception {
    ParsedConfigKey key = ParsedConfigKey.parse("datadog/2/APM_TRACING/config_overrides/config");
    ConfigurationPoller poller = mock(ConfigurationPoller.class);
    SharedCommunicationObjects sco = createScoWithPoller(poller);

    ProductListener[] capturedUpdater = {null};
    doAnswer(
            inv -> {
              capturedUpdater[0] = inv.getArgument(1, ProductListener.class);
              return null;
            })
        .when(poller)
        .addListener(eq(Product.APM_TRACING), any(ProductListener.class));

    CoreTracer tracer =
        CoreTracer.builder().sharedCommunicationObjects(sco).pollForTracingConfiguration().build();
    unclosedTracers.add(tracer);

    try {
      assertFalse(tracer.captureTraceConfig().isDataStreamsEnabled());
      assertFalse(tracer.captureTraceConfig().mergedTracerTags.containsKey(DDTags.DSM_ENABLED));

      String json = "{\"lib_config\":{\"data_streams_enabled\": true}}";
      capturedUpdater[0].accept(key, json.getBytes(StandardCharsets.UTF_8), null);
      capturedUpdater[0].commit(null);

      ConfigSnapshot config = tracer.captureTraceConfig();
      assertTrue(config.isDataStreamsEnabled());
      assertEquals(1, config.mergedTracerTags.get(DDTags.DSM_ENABLED));

      capturedUpdater[0].remove(key, null);
      capturedUpdater[0].commit(null);

      assertFalse(tracer.captureTraceConfig().mergedTracerTags.containsKey(DDTags.DSM_ENABLED));
    } finally {
      tracer.close();
    }
  }

  /**
   * Data Streams Monitoring off at startup and enabled by remote config must register its
   * propagator, which instrumentations such as Kafka look up per message.
   */
  @Test
  void remoteConfigDataStreamsEnableRegistersPropagator() throws Exception {
    ParsedConfigKey key = ParsedConfigKey.parse("datadog/2/APM_TRACING/config_overrides/config");
    ConfigurationPoller poller = mock(ConfigurationPoller.class);
    SharedCommunicationObjects sco = createScoWithPoller(poller);

    ProductListener[] capturedUpdater = {null};
    doAnswer(
            inv -> {
              capturedUpdater[0] = inv.getArgument(1, ProductListener.class);
              return null;
            })
        .when(poller)
        .addListener(eq(Product.APM_TRACING), any(ProductListener.class));

    CoreTracer tracer =
        CoreTracer.builder().sharedCommunicationObjects(sco).pollForTracingConfiguration().build();
    unclosedTracers.add(tracer);

    try {
      Propagator dsmPropagator =
          ((DataStreamsMonitoring) tracer.getDataStreamsMonitoring()).propagator();
      assertNotSame(dsmPropagator, Propagators.forConcern(DSM_CONCERN));

      String json = "{\"lib_config\":{\"data_streams_enabled\": true}}";
      capturedUpdater[0].accept(key, json.getBytes(StandardCharsets.UTF_8), null);
      capturedUpdater[0].commit(null);

      assertSame(dsmPropagator, Propagators.forConcern(DSM_CONCERN));

      // Stays registered once disabled: the propagator checks the live config itself
      capturedUpdater[0].remove(key, null);
      capturedUpdater[0].commit(null);

      assertFalse(tracer.captureTraceConfig().isDataStreamsEnabled());
      assertSame(dsmPropagator, Propagators.forConcern(DSM_CONCERN));
    } finally {
      tracer.close();
    }
  }

  /** A remote config DSM enable applied while the tracer is still being constructed is kept. */
  @Test
  void remoteConfigDataStreamsEnableDuringConstructionRegistersPropagator() throws Exception {
    ParsedConfigKey key = ParsedConfigKey.parse("datadog/2/APM_TRACING/config_overrides/config");
    ConfigurationPoller poller = mock(ConfigurationPoller.class);
    SharedCommunicationObjects sco = createScoWithPoller(poller);

    // Applied when the poller starts, before the constructor creates Data Streams Monitoring
    doAnswer(
            inv -> {
              ProductListener updater = inv.getArgument(1, ProductListener.class);
              String json = "{\"lib_config\":{\"data_streams_enabled\": true}}";
              updater.accept(key, json.getBytes(StandardCharsets.UTF_8), null);
              updater.commit(null);
              return null;
            })
        .when(poller)
        .addListener(eq(Product.APM_TRACING), any(ProductListener.class));

    CoreTracer tracer =
        CoreTracer.builder().sharedCommunicationObjects(sco).pollForTracingConfiguration().build();
    unclosedTracers.add(tracer);

    try {
      assertTrue(tracer.captureTraceConfig().isDataStreamsEnabled());
      Propagator dsmPropagator =
          ((DataStreamsMonitoring) tracer.getDataStreamsMonitoring()).propagator();
      assertSame(dsmPropagator, Propagators.forConcern(DSM_CONCERN));
    } finally {
      tracer.close();
    }
  }

  @Test
  void dataStreamsEnabledAtStartupRegistersPropagator() {
    injectSysConfig(GeneralConfig.DATA_STREAMS_ENABLED, "true");
    CoreTracer tracer = tracerBuilder().build();

    try {
      Propagator dsmPropagator =
          ((DataStreamsMonitoring) tracer.getDataStreamsMonitoring()).propagator();
      assertSame(dsmPropagator, Propagators.forConcern(DSM_CONCERN));
    } finally {
      tracer.close();
    }
  }

  /**
   * Remote config {@code tracing_tags} overrides the global tags ({@code DD_TAGS}), and removing
   * the override restores them, matching system-tests' {@code
   * TestDynamicConfigV2.test_tracing_client_tracing_tags}. The override replaces the span tags
   * ({@code DD_TRACE_SPAN_TAGS}) too, even when it's empty.
   */
  @TableTest({
    "scenario                  | localTagsKey    | overrideTags          | expectedWithOverride",
    "DD_TAGS                   | tags            | '[\"rc_key:rc_val\"]' | [rc_key: rc_val]    ",
    "DD_TRACE_SPAN_TAGS        | trace.span.tags | '[\"rc_key:rc_val\"]' | [rc_key: rc_val]    ",
    "empty, DD_TRACE_SPAN_TAGS | trace.span.tags | '[]'                  | [:]                 "
  })
  void remoteConfigTracingTagsOverrideGlobalTags(
      String scenario,
      String localTagsKey,
      String overrideTags,
      Map<String, String> expectedWithOverride)
      throws Exception {
    ParsedConfigKey key = ParsedConfigKey.parse("datadog/2/APM_TRACING/config_overrides/config");
    ConfigurationPoller poller = mock(ConfigurationPoller.class);
    SharedCommunicationObjects sco = createScoWithPoller(poller);

    ProductListener[] capturedUpdater = {null};
    doAnswer(
            inv -> {
              capturedUpdater[0] = inv.getArgument(1, ProductListener.class);
              return null;
            })
        .when(poller)
        .addListener(eq(Product.APM_TRACING), any(ProductListener.class));

    injectSysConfig(localTagsKey, "local_key:local_val");
    CoreTracer tracer =
        CoreTracer.builder().sharedCommunicationObjects(sco).pollForTracingConfiguration().build();
    unclosedTracers.add(tracer);

    try {
      Map<String, String> localTags = buildStringMap("local_key", "local_val");
      assertEquals(localTags, tracer.captureTraceConfig().mergedTracerTags);

      String json = "{\"lib_config\":{\"tracing_tags\": " + overrideTags + "}}";
      capturedUpdater[0].accept(key, json.getBytes(StandardCharsets.UTF_8), null);
      capturedUpdater[0].commit(null);

      assertEquals(expectedWithOverride, tracer.captureTraceConfig().mergedTracerTags);

      capturedUpdater[0].remove(key, null);
      capturedUpdater[0].commit(null);

      assertEquals(localTags, tracer.captureTraceConfig().mergedTracerTags);
    } finally {
      tracer.close();
    }
  }

  /**
   * The config snapshot keeps the global tags apart from the span defaults, so an OTLP export can
   * carry the global tags as resource attributes. A remote config override replaces both.
   */
  @Test
  void configSnapshotSeparatesGlobalTagsFromSpanDefaults() throws Exception {
    ParsedConfigKey key = ParsedConfigKey.parse("datadog/2/APM_TRACING/config_overrides/config");
    ConfigurationPoller poller = mock(ConfigurationPoller.class);
    SharedCommunicationObjects sco = createScoWithPoller(poller);

    ProductListener[] capturedUpdater = {null};
    doAnswer(
            inv -> {
              capturedUpdater[0] = inv.getArgument(1, ProductListener.class);
              return null;
            })
        .when(poller)
        .addListener(eq(Product.APM_TRACING), any(ProductListener.class));

    injectSysConfig(GeneralConfig.TAGS, "global_key:global_val,shared_key:global_val");
    injectSysConfig(TracerConfig.SPAN_TAGS, "span_key:span_val,shared_key:span_val");
    injectSysConfig(GeneralConfig.ENV, "prod");
    injectSysConfig(GeneralConfig.VERSION, "1.2.3");
    CoreTracer tracer =
        CoreTracer.builder().sharedCommunicationObjects(sco).pollForTracingConfiguration().build();
    unclosedTracers.add(tracer);

    try {
      Map<String, String> spanDefaults =
          buildStringMap("span_key", "span_val", "shared_key", "span_val", "env", "prod");

      ConfigSnapshot config = tracer.captureTraceConfig();
      // Config adds DD_ENV and DD_VERSION to the global tags
      assertEquals(
          buildStringMap(
              "global_key", "global_val",
              "shared_key", "global_val",
              "env", "prod",
              "version", "1.2.3"),
          config.globalTags);
      assertEquals(spanDefaults, config.spanDefaultTags);
      assertEquals(
          buildStringMap(
              "global_key", "global_val",
              "span_key", "span_val",
              "shared_key", "span_val",
              "env", "prod"),
          config.mergedTracerTags);

      String json = "{\"lib_config\":{\"tracing_tags\": [\"rc_key:rc_val\"]}}";
      capturedUpdater[0].accept(key, json.getBytes(StandardCharsets.UTF_8), null);
      capturedUpdater[0].commit(null);

      config = tracer.captureTraceConfig();
      // the override keeps the configured env and version
      assertEquals(
          buildStringMap("rc_key", "rc_val", "env", "prod", "version", "1.2.3"), config.globalTags);
      assertEquals(buildStringMap("env", "prod"), config.spanDefaultTags);
      assertEquals(buildStringMap("rc_key", "rc_val", "env", "prod"), config.mergedTracerTags);

      capturedUpdater[0].remove(key, null);
      capturedUpdater[0].commit(null);

      config = tracer.captureTraceConfig();
      assertEquals(spanDefaults, config.spanDefaultTags);
    } finally {
      tracer.close();
    }
  }

  /**
   * Serializers get the global tags and span defaults of the snapshot the trace started with, so a
   * config change mid-trace can't split one trace across two sets.
   */
  @Test
  void metadataCarriesTheTraceConfigTagLevels() {
    Properties properties = new Properties();
    properties.setProperty(GeneralConfig.TAGS, "global_key:global_val");
    properties.setProperty(TracerConfig.SPAN_TAGS, "span_key:span_val");
    CoreTracer tracer = CoreTracer.builder().withProperties(properties).build();
    unclosedTracers.add(tracer);

    try {
      ConfigSnapshot traceStartConfig = tracer.captureTraceConfig();
      DDSpan span = (DDSpan) tracer.buildSpan("datadog", "my_span").start();

      Properties changed = new Properties();
      changed.setProperty(GeneralConfig.TAGS, "other_key:other_val");
      tracer.rebuildTraceConfig(Config.get(changed));
      assertNotSame(traceStartConfig.globalTags, tracer.captureTraceConfig().globalTags);

      Metadata[] captured = {null};
      span.processTagsAndBaggage(metadata -> captured[0] = metadata, 0);

      assertSame(traceStartConfig.globalTags, captured[0].getGlobalTags());
      assertSame(traceStartConfig.spanDefaultTags, captured[0].getSpanDefaultTags());
      assertEquals(buildStringMap("global_key", "global_val"), captured[0].getGlobalTags());
      assertEquals(buildStringMap("span_key", "span_val"), captured[0].getSpanDefaultTags());
    } finally {
      tracer.close();
    }
  }

  static final String ACTION_JSON =
      "'{\"action\": \"enable\", \"lib_config\":"
          + "{\"tracing_sampling_rate\": null,"
          + " \"log_injection_enabled\": null, "
          + "\"tracing_header_tags\": null,"
          + " \"runtime_metrics_enabled\": null,"
          + "\"tracing_debug\": null,"
          + " \"tracing_service_mapping\": null,"
          + "\"tracing_sampling_rules\": null,"
          + " \"span_sampling_rules\": null,"
          + "\"data_streams_enabled\": null,"
          + " \"tracing_enabled\": false}}'";

  @TableTest({
    "scenario         | json                                            | expectedValue",
    "tracing disabled | '{\"lib_config\":{\"tracing_enabled\": false}}' | false        ",
    "tracing enabled  | '{\"lib_config\":{\"tracing_enabled\": true}}'  | true         "
  })
  @ParameterizedTest
  @CsvSource(delimiter = '|', value = "action with tracing disabled | " + ACTION_JSON + " | false")
  void verifyConfigurationPollingWithTracingEnabled(
      String scenario, String json, boolean expectedValue) throws Exception {
    ParsedConfigKey key = ParsedConfigKey.parse("datadog/2/APM_TRACING/config_overrides/config");
    ConfigurationPoller poller = mock(ConfigurationPoller.class);
    SharedCommunicationObjects sco = createScoWithPoller(poller);

    ProductListener[] capturedUpdater = {null};
    doAnswer(
            inv -> {
              capturedUpdater[0] = inv.getArgument(1, ProductListener.class);
              return null;
            })
        .when(poller)
        .addListener(eq(Product.APM_TRACING), any(ProductListener.class));

    CoreTracer tracer =
        CoreTracer.builder().sharedCommunicationObjects(sco).pollForTracingConfiguration().build();
    unclosedTracers.add(tracer);

    try {
      verify(poller).addListener(eq(Product.APM_TRACING), any(ProductListener.class));
      assertNotNull(capturedUpdater[0]);
      assertTrue(tracer.captureTraceConfig().isTraceEnabled());

      capturedUpdater[0].accept(key, json.getBytes(StandardCharsets.UTF_8), null);
      capturedUpdater[0].commit(null);

      assertEquals(expectedValue, tracer.captureTraceConfig().isTraceEnabled());
    } finally {
      tracer.close();
    }
  }

  @TableTest({
    "scenario  | preferred | expected",
    "no pref   |           | test    ",
    "with pref | some      | some    "
  })
  void testLocalRootServiceNameOverride(String preferred, String expected) {
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).serviceName("test").build();
    tracer.updatePreferredServiceName(preferred, preferred);
    try {
      DDSpan span = (DDSpan) tracer.startSpan("", "test");
      span.finish();
      assertEquals(expected, span.getServiceName());
      if (preferred != null) {
        assertTrue(ServiceNameCollector.get().getServices().contains(preferred));
      }
    } finally {
      tracer.close();
    }
  }

  @Test
  @WithConfig(key = GeneralConfig.SERVICE_NAME, value = "dd_service_name")
  @WithConfig(key = GeneralConfig.VERSION, value = "1.0.0")
  void testDdVersionExistsOnlyIfServiceEqDdService() {
    TagsPostProcessorFactory.withAddInternalTags(true);
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
    try {
      DDSpan span =
          (DDSpan)
              tracer.buildSpan("datadog", "def").withTag(GeneralConfig.SERVICE_NAME, "foo").start();
      span.finish();
      assertEquals("foo", span.getServiceName());
      assertFalse(span.getTags().containsKey("version"));

      DDSpan span2 = (DDSpan) tracer.buildSpan("datadog", "abc").start();
      span2.finish();
      assertEquals("dd_service_name", span2.getServiceName());
      assertEquals("1.0.0", String.valueOf(span2.getTags().get("version")));
    } finally {
      tracer.close();
    }
  }

  @Test
  void agentDrainsTelemetryBetweenTracerListenersAndResourceCleanup() {
    SharedCommunicationObjects sco = SharedCommunicationObjects.forAgent(true);
    HealthMetrics health = mock(HealthMetrics.class);
    Runnable listener = mock(Runnable.class);
    Runnable drain = mock(Runnable.class);
    CoreTracer tracer =
        tracerBuilder().sharedCommunicationObjects(sco).healthMetrics(health).build();
    tracer.addShutdownListener(listener);
    sco.agentShutdown().register(TELEMETRY, drain);

    tracerBuilder().build().close();
    verifyNoInteractions(listener, drain);
    sco.agentShutdown().run();

    InOrder order = inOrder(listener, drain, health);
    order.verify(listener).run();
    order.verify(drain).run();
    order.verify(health).close();
  }

  @Test
  void flushesOnTracerCloseIfConfiguredToDoSo() {
    WriterWithExplicitFlush writer = new WriterWithExplicitFlush();
    CoreTracer tracer = tracerBuilder().writer(writer).flushOnClose(true).build();
    tracer.buildSpan("datadog", "my_span").start().finish();
    tracer.close();
    assertFalse(writer.flushedTraces.isEmpty());
  }

  @TableTest({
    "scenario                    | service | env | targetService | targetEnv",
    "diff target service         | service | env | service_1     | env      ",
    "diff target env             | service | env | service       | env_1    ",
    "diff target service and env | service | env | service_2     | env_2    "
  })
  void verifyNoFilteringOfServiceEnvWhenMismatchedWithDdServiceDdEnv(
      String service, String env, String targetService, String targetEnv) throws Exception {
    injectSysConfig(GeneralConfig.SERVICE_NAME, service);
    injectSysConfig(GeneralConfig.ENV, env);

    ParsedConfigKey key = ParsedConfigKey.parse("datadog/2/APM_TRACING/config_overrides/config");
    ConfigurationPoller poller = mock(ConfigurationPoller.class);
    SharedCommunicationObjects sco = createScoWithPoller(poller);

    ProductListener[] capturedUpdater = {null};
    doAnswer(
            inv -> {
              capturedUpdater[0] = inv.getArgument(1, ProductListener.class);
              return null;
            })
        .when(poller)
        .addListener(eq(Product.APM_TRACING), any(ProductListener.class));

    CoreTracer tracer =
        CoreTracer.builder().sharedCommunicationObjects(sco).pollForTracingConfiguration().build();
    unclosedTracers.add(tracer);

    try {
      verify(poller).addListener(eq(Product.APM_TRACING), any(ProductListener.class));
      assertNotNull(capturedUpdater[0]);
      assertEquals(Collections.emptyMap(), tracer.captureTraceConfig().getServiceMapping());

      String json =
          String.format(
              "{\"service_target\":{\"service\":\"%s\",\"env\":\"%s\"},"
                  + "\"lib_config\":{\"tracing_service_mapping\":"
                  + "[{\"from_key\":\"foobar\",\"to_name\":\"bar\"}]}}",
              targetService, targetEnv);

      capturedUpdater[0].accept(key, json.getBytes(StandardCharsets.UTF_8), null);
      capturedUpdater[0].commit(null);

      assertEquals(
          buildStringMap("foobar", "bar"), tracer.captureTraceConfig().getServiceMapping());
    } finally {
      tracer.close();
    }
  }

  @Test
  void serviceNameSourceIsRecordedWhenUsingTwoParameterSetServiceName() {
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
    try {
      DDSpan span = (DDSpan) tracer.buildSpan("datadog", "operation").start();
      span.setServiceName("custom-service", "my-integration");
      DDSpan child = (DDSpan) tracer.buildSpan("datadog", "child").start();
      child.finish();
      span.finish();

      assertEquals("custom-service", span.getServiceName());
      assertEquals("my-integration", span.getTag(DDTags.DD_SVC_SRC));
    } finally {
      tracer.close();
    }
  }

  @Test
  void serviceNameSourceIsMarkedAsManualWhenUsingOneParameterSetServiceName() {
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
    try {
      DDSpan span = (DDSpan) tracer.buildSpan("datadog", "operation").start();
      span.setServiceName("custom-service", "my-integration");
      span.setServiceName("another");
      span.finish();

      assertEquals("another", span.getServiceName());
      assertEquals(ServiceNameSources.MANUAL, span.getTag(DDTags.DD_SVC_SRC));
    } finally {
      tracer.close();
    }
  }

  @Test
  void serviceNameSourceIsMissingWhenNotExplicitlySettingServiceName() {
    CoreTracer tracer = tracerBuilder().writer(new ListWriter()).build();
    try {
      DDSpan span = (DDSpan) tracer.buildSpan("datadog", "operation").start();
      span.finish();

      assertEquals(tracer.serviceName, span.getServiceName());
      assertNull(span.getTag(DDTags.DD_SVC_SRC));
    } finally {
      tracer.close();
    }
  }

  // --- helpers ---

  private SharedCommunicationObjects createScoWithPoller(ConfigurationPoller poller)
      throws Exception {
    SharedCommunicationObjects sco = new SharedCommunicationObjects();
    sco.agentHttpClient = mock(OkHttpClient.class);
    sco.monitoring = mock(Monitoring.class);
    sco.agentUrl = HttpUrl.get("https://example.com");
    sco.setFeaturesDiscovery(mock(DDAgentFeaturesDiscovery.class));
    Field pollerField = SharedCommunicationObjects.class.getDeclaredField("configurationPoller");
    pollerField.setAccessible(true);
    pollerField.set(sco, poller);
    return sco;
  }

  private static Map<String, String> buildStringMap(String... keyValues) {
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i < keyValues.length; i += 2) {
      map.put(keyValues[i], keyValues[i + 1]);
    }
    return map;
  }

  // --- inner classes ---

  /**
   * A profiling context integration whose availability can be released after the tracer has been
   * built, the way an integration whose construction is deferred off the premain thread does.
   */
  static class FakeContextIntegration implements ProfilingContextIntegration {
    boolean deferAvailability;
    private Runnable availabilityCallback;

    @Override
    public String name() {
      return FAKE_ENGINE;
    }

    @Override
    public void onRootSpanFinished(AgentSpan rootSpan, EndpointTracker tracker) {}

    @Override
    public EndpointTracker onRootSpanStarted(AgentSpan rootSpan) {
      return EndpointTracker.NO_OP;
    }

    @Override
    public Timing start(TimerType type) {
      return Timing.NoOp.INSTANCE;
    }

    @Override
    public void whenAvailable(Runnable callback) {
      if (deferAvailability) {
        this.availabilityCallback = callback;
      } else {
        callback.run();
      }
    }

    void becomeAvailable() {
      Runnable callback = this.availabilityCallback;
      this.availabilityCallback = null;
      if (callback != null) {
        callback.run();
      }
    }
  }

  static class WriterWithExplicitFlush implements datadog.trace.common.writer.Writer {
    final List<List<DDSpan>> writtenTraces = new CopyOnWriteArrayList<>();
    final List<List<DDSpan>> flushedTraces = new CopyOnWriteArrayList<>();

    @Override
    public void write(List<DDSpan> trace) {
      writtenTraces.add(trace);
    }

    @Override
    public void start() {}

    @Override
    public boolean flush() {
      flushedTraces.addAll(writtenTraces);
      writtenTraces.clear();
      return true;
    }

    @Override
    public void close() {}

    @Override
    public void incrementDropCounts(int spanCount) {}
  }
}
