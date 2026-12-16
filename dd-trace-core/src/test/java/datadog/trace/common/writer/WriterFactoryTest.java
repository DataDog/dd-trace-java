package datadog.trace.common.writer;

import static datadog.trace.api.config.GeneralConfig.TRACE_STATS_COMPUTATION_ENABLED;
import static datadog.trace.api.config.OtlpConfig.OTEL_TRACES_SPAN_METRICS_ENABLED;
import static datadog.trace.api.config.OtlpConfig.OTLP_TRACES_COMPRESSION;
import static datadog.trace.api.config.OtlpConfig.OTLP_TRACES_PROTOCOL;
import static datadog.trace.api.config.OtlpConfig.OTLP_TRACES_TIMEOUT;
import static datadog.trace.api.config.OtlpConfig.TRACE_OTEL_EXPORTER;
import static datadog.trace.api.config.TracerConfig.WRITER_TYPE;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.communication.ddagent.DDAgentFeaturesDiscovery;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.trace.agent.test.server.http.JavaTestHttpServer;
import datadog.trace.api.Config;
import datadog.trace.api.civisibility.CiVisibilityConfig;
import datadog.trace.api.civisibility.CiVisibilityCoverageConfig;
import datadog.trace.api.config.OtlpConfig;
import datadog.trace.api.intake.TrackType;
import datadog.trace.api.llmobs.LLMObsConfig;
import datadog.trace.api.stats.TraceStatsConfig;
import datadog.trace.api.writer.WriterConfig;
import datadog.trace.common.metrics.ClientStatsAggregator;
import datadog.trace.common.metrics.MetricsAggregator;
import datadog.trace.common.metrics.MetricsAggregatorFactory;
import datadog.trace.common.metrics.NoOpMetricsAggregator;
import datadog.trace.common.sampling.RateByServiceTraceSampler;
import datadog.trace.common.sampling.Sampler;
import datadog.trace.common.writer.ddagent.DDAgentApi;
import datadog.trace.common.writer.ddagent.Prioritization;
import datadog.trace.common.writer.ddagent.SpanBudget;
import datadog.trace.common.writer.ddagent.TraceMapperV0_4;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.test.util.DDJavaSpecification;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Collectors;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class WriterFactoryTest extends DDJavaSpecification {

  @TableTest({
    "scenario                                    | configuredType                             | hasEvpProxy | evpProxySupportsCompression | isCiVisibilityAgentlessEnabled | expectedWriterClass                              | expectedApiClass                                   | isCompressionEnabled",
    "LoggingWriter agentless                     | LoggingWriter                              | true        | false                       | true                           | datadog.trace.common.writer.LoggingWriter        |                                                    | false               ",
    "PrintingWriter agentless                    | PrintingWriter                             | true        | false                       | true                           | datadog.trace.common.writer.PrintingWriter       |                                                    | false               ",
    "TraceStructureWriter agentless              | TraceStructureWriter                       | true        | false                       | true                           | datadog.trace.common.writer.TraceStructureWriter |                                                    | false               ",
    "MultiWriter agentless                       | 'MultiWriter:LoggingWriter,PrintingWriter' | true        | false                       | true                           | datadog.trace.common.writer.MultiWriter          |                                                    | false               ",
    "DDIntakeWriter evp agentless                | DDIntakeWriter                             | true        | false                       | true                           | datadog.trace.common.writer.DDIntakeWriter       | datadog.trace.common.writer.ddintake.DDIntakeApi   | true                ",
    "DDIntakeWriter evp not agentless            | DDIntakeWriter                             | true        | false                       | false                          | datadog.trace.common.writer.DDIntakeWriter       | datadog.trace.common.writer.ddintake.DDEvpProxyApi | false               ",
    "DDIntakeWriter no evp agentless             | DDIntakeWriter                             | false       | false                       | true                           | datadog.trace.common.writer.DDIntakeWriter       | datadog.trace.common.writer.ddintake.DDIntakeApi   | true                ",
    "DDIntakeWriter no evp not agentless         | DDIntakeWriter                             | false       | false                       | false                          | datadog.trace.common.writer.DDIntakeWriter       | datadog.trace.common.writer.ddintake.DDIntakeApi   | true                ",
    "DDAgentWriter evp agentless                 | DDAgentWriter                              | true        | false                       | true                           | datadog.trace.common.writer.DDIntakeWriter       | datadog.trace.common.writer.ddintake.DDIntakeApi   | true                ",
    "DDAgentWriter evp not agentless             | DDAgentWriter                              | true        | false                       | false                          | datadog.trace.common.writer.DDIntakeWriter       | datadog.trace.common.writer.ddintake.DDEvpProxyApi | false               ",
    "DDAgentWriter evp compression not agentless | DDAgentWriter                              | true        | true                        | false                          | datadog.trace.common.writer.DDIntakeWriter       | datadog.trace.common.writer.ddintake.DDEvpProxyApi | true                ",
    "DDAgentWriter no evp agentless              | DDAgentWriter                              | false       | false                       | true                           | datadog.trace.common.writer.DDIntakeWriter       | datadog.trace.common.writer.ddintake.DDIntakeApi   | true                ",
    "DDAgentWriter no evp not agentless          | DDAgentWriter                              | false       | false                       | false                          | datadog.trace.common.writer.DDAgentWriter        | datadog.trace.common.writer.ddagent.DDAgentApi     | false               ",
    "not-found evp agentless                     | 'not-found'                                | true        | false                       | true                           | datadog.trace.common.writer.DDIntakeWriter       | datadog.trace.common.writer.ddintake.DDIntakeApi   | true                ",
    "not-found evp not agentless                 | 'not-found'                                | true        | false                       | false                          | datadog.trace.common.writer.DDIntakeWriter       | datadog.trace.common.writer.ddintake.DDEvpProxyApi | false               ",
    "not-found no evp agentless                  | 'not-found'                                | false       | false                       | true                           | datadog.trace.common.writer.DDIntakeWriter       | datadog.trace.common.writer.ddintake.DDIntakeApi   | true                ",
    "not-found no evp not agentless              | 'not-found'                                | false       | false                       | false                          | datadog.trace.common.writer.DDAgentWriter        | datadog.trace.common.writer.ddagent.DDAgentApi     | false               "
  })
  void testWriterCreationForCiVisibility(
      String configuredType,
      boolean hasEvpProxy,
      boolean evpProxySupportsCompression,
      boolean isCiVisibilityAgentlessEnabled,
      Class<?> expectedWriterClass,
      Class<?> expectedApiClass,
      boolean isCompressionEnabled)
      throws Exception {
    Config config = mock(Config.class);
    when(config.getApiKey()).thenReturn("my-api-key");
    when(config.getAgentUrl()).thenReturn("http://my-agent.url");
    stubPrioritization(config, Prioritization.FAST_LANE);
    when(config.isTracerMetricsEnabled()).thenReturn(true);
    when(config.getTraceStatsConfig()).thenReturn(mock(TraceStatsConfig.class));
    when(config.isCiVisibilityEnabled()).thenReturn(true);
    when(config.getCiVisibilityCoverageConfig()).thenReturn(mock(CiVisibilityCoverageConfig.class));
    CiVisibilityConfig ciVisibility = mock(CiVisibilityConfig.class);
    when(config.getCiVisibilityConfig()).thenReturn(ciVisibility);
    when(ciVisibility.agentlessEnabled()).thenReturn(isCiVisibilityAgentlessEnabled);

    // Mock agent info response
    Response response =
        buildHttpResponse(
            hasEvpProxy, evpProxySupportsCompression, HttpUrl.parse("http://my-agent.url/info"));

    // Mock HTTP client that simulates delayed response for async feature discovery
    Call mockCall = mock(Call.class);
    OkHttpClient mockHttpClient = mock(OkHttpClient.class);
    when(mockCall.execute())
        .thenAnswer(inv -> {
          // Add a delay
          Thread.sleep(400);
          return response;
        });
    when(mockHttpClient.newCall(any(Request.class))).thenReturn(mockCall);

    // Create SharedCommunicationObjects with mocked HTTP client
    SharedCommunicationObjects sharedComm = new SharedCommunicationObjects();
    sharedComm.agentHttpClient = mockHttpClient;
    sharedComm.agentUrl = HttpUrl.parse("http://my-agent.url");
    sharedComm.createRemaining(config);
    Sampler sampler = mock(Sampler.class);

    Writer writer =
        WriterFactory.createWriter(
            config, sharedComm, sampler, null, HealthMetrics.NO_OP, configuredType);

    List<Class<?>> expectedApiClasses =
        expectedApiClass != null ? singletonList(expectedApiClass) : null;
    Collection<RemoteApi> apis;
    List<Class<?>> apiClasses;
    if (expectedApiClasses != null) {
      apis = ((RemoteWriter) writer).getApis();
      apiClasses = apis.stream().map(Object::getClass).collect(Collectors.toList());
    } else {
      apis = java.util.Collections.emptyList();
      apiClasses = java.util.Collections.emptyList();
    }

    assertEquals(expectedWriterClass, writer.getClass());
    assertTrue(expectedApiClasses == null || apiClasses.equals(expectedApiClasses));
    assertTrue(
        expectedApiClasses == null
            || apis.stream().allMatch(api -> api.isCompressionEnabled() == isCompressionEnabled));
  }

  @TableTest({
    "scenario                        | configuredType | agentRunning | hasEvpProxy | isLlmObsAgentlessEnabled | expectedWriterClass                        | expectedLlmObsApiClass                            ",
    "evp proxy not agentless         | DDIntakeWriter | true         | true        | false                    | datadog.trace.common.writer.DDIntakeWriter | datadog.trace.common.writer.ddintake.DDEvpProxyApi",
    "no evp not agentless            | DDIntakeWriter | true         | false       | false                    | datadog.trace.common.writer.DDIntakeWriter | datadog.trace.common.writer.ddintake.DDIntakeApi  ",
    "agent not running not agentless | DDIntakeWriter | false        | false       | false                    | datadog.trace.common.writer.DDIntakeWriter | datadog.trace.common.writer.ddintake.DDIntakeApi  ",
    "evp proxy agentless             | DDIntakeWriter | true         | true        | true                     | datadog.trace.common.writer.DDIntakeWriter | datadog.trace.common.writer.ddintake.DDIntakeApi  ",
    "no evp agentless                | DDIntakeWriter | true         | false       | true                     | datadog.trace.common.writer.DDIntakeWriter | datadog.trace.common.writer.ddintake.DDIntakeApi  ",
    "agent not running agentless     | DDIntakeWriter | false        | false       | true                     | datadog.trace.common.writer.DDIntakeWriter | datadog.trace.common.writer.ddintake.DDIntakeApi  "
  })
  void testWriterCreationForLlmObservability(
      String configuredType,
      boolean agentRunning,
      boolean hasEvpProxy,
      boolean isLlmObsAgentlessEnabled,
      Class<?> expectedWriterClass,
      Class<?> expectedLlmObsApiClass)
      throws Exception {
    Config config = mock(Config.class);
    when(config.getApiKey()).thenReturn("my-api-key");
    when(config.getAgentUrl()).thenReturn("http://my-agent.url");
    stubPrioritization(config, Prioritization.FAST_LANE);
    when(config.isTracerMetricsEnabled()).thenReturn(true);
    when(config.getTraceStatsConfig()).thenReturn(mock(TraceStatsConfig.class));
    when(config.isLlmObsEnabled()).thenReturn(true);
    LLMObsConfig llmObs = mock(LLMObsConfig.class);
    when(llmObs.agentlessEnabled()).thenReturn(isLlmObsAgentlessEnabled);
    when(config.getLlmObsConfig()).thenReturn(llmObs);
    when(config.getCiVisibilityConfig()).thenReturn(mock(CiVisibilityConfig.class));
    when(config.getCiVisibilityCoverageConfig()).thenReturn(mock(CiVisibilityCoverageConfig.class));

    // Mock agent info response
    Response response;
    if (agentRunning) {
      response = buildHttpResponse(hasEvpProxy, true, HttpUrl.parse("http://my-agent.url/info"));
    } else {
      response = buildHttpResponseNotOk(HttpUrl.parse("http://my-agent.url/info"));
    }

    // Mock HTTP client that simulates delayed response for async feature discovery
    Call mockCall = mock(Call.class);
    OkHttpClient mockHttpClient = mock(OkHttpClient.class);
    when(mockCall.execute())
        .thenAnswer(inv -> {
          // Add a delay
          Thread.sleep(400);
          return response;
        });
    when(mockHttpClient.newCall(any(Request.class))).thenReturn(mockCall);

    // Create SharedCommunicationObjects with mocked HTTP client
    SharedCommunicationObjects sharedComm = new SharedCommunicationObjects();
    sharedComm.agentHttpClient = mockHttpClient;
    sharedComm.agentUrl = HttpUrl.parse("http://my-agent.url");
    sharedComm.createRemaining(config);
    Sampler sampler = mock(Sampler.class);

    Writer writer =
        WriterFactory.createWriter(
            config, sharedComm, sampler, null, HealthMetrics.NO_OP, configuredType);
    List<Class<?>> llmObsApiClasses =
        ((RemoteWriter) writer)
            .getApis().stream()
                .filter(api -> {
                  try {
                    Field trackTypeField = api.getClass().getDeclaredField("trackType");
                    trackTypeField.setAccessible(true);
                    return trackTypeField.get(api) == TrackType.LLMOBS;
                  } catch (Exception e) {
                    return false;
                  }
                })
                .map(Object::getClass)
                .collect(Collectors.toList());

    assertEquals(expectedWriterClass, writer.getClass());
    assertEquals(singletonList(expectedLlmObsApiClass), llmObsApiClasses);
  }

  @TableTest({
    "scenario     | protocol      | compression | endpoint                               | expectedSenderClass                           | expectedUrl                                                                             | expectedGzip",
    "http no gzip | HTTP_PROTOBUF | NONE        | 'http://otel-collector:4318/v1/traces' | datadog.trace.core.otlp.common.OtlpHttpSender | 'http://otel-collector:4318/v1/traces'                                                  | false       ",
    "http gzip    | HTTP_PROTOBUF | GZIP        | 'http://otel-collector:4318/v1/traces' | datadog.trace.core.otlp.common.OtlpHttpSender | 'http://otel-collector:4318/v1/traces'                                                  | true        ",
    "grpc no gzip | GRPC          | NONE        | 'http://otel-collector:4317'           | datadog.trace.core.otlp.common.OtlpGrpcSender | 'http://otel-collector:4317/opentelemetry.proto.collector.trace.v1.TraceService/Export' | false       "
  })
  void testWriterCreationForOtlpWriter(
      OtlpConfig.Protocol protocol,
      OtlpConfig.Compression compression,
      String endpoint,
      Class<?> expectedSenderClass,
      String expectedUrl,
      boolean expectedGzip)
      throws Exception {
    Config config = mock(Config.class);
    Map<String, String> headers = new HashMap<>();
    headers.put("api-key", "secret");

    when(writerConfig(config).flushInterval()).thenReturn(1.0f);
    when(config.getOtlpTracesEndpoint()).thenReturn(endpoint);
    when(config.getOtlpTracesHeaders()).thenReturn(headers);
    Properties properties = new Properties();
    properties.setProperty(OTLP_TRACES_PROTOCOL, protocol.name());
    properties.setProperty(OTLP_TRACES_COMPRESSION, compression.name());
    properties.setProperty(OTLP_TRACES_TIMEOUT, "5000");
    when(config.getOtlpTracesConfig()).thenReturn(Config.get(properties).getOtlpTracesConfig());
    stubPrioritization(config, Prioritization.FAST_LANE);

    // OTLP branch in WriterFactory does not consult sharedComm or sampler, so nulls are safe here.
    Writer writer =
        WriterFactory.createWriter(config, null, null, null, HealthMetrics.NO_OP, "OtlpWriter");
    Object sender = readField(writer, "sender");

    assertEquals(OtlpWriter.class, writer.getClass());
    assertEquals(expectedSenderClass, sender.getClass());
    assertEquals(expectedUrl, readField(sender, "url").toString());
    assertEquals(headers, readField(sender, "headers"));
    assertEquals(expectedGzip, readField(sender, "gzip"));

    writer.close();
  }

  @TableTest({
    "scenario                 | exporter | writerType                             | nativeMetrics | spanMetrics | agentSupportsMetrics | statsWriter | agentWriter",
    "native default           |          |                                        | true          | false       | true                 | native      | true       ",
    "native disabled          |          |                                        | false         | false       | true                 | none        | true       ",
    "agent without stats      |          |                                        | true          | false       | false                | native      | true       ",
    "OTLP default             | otlp     |                                        | true          | false       | true                 | none        | false      ",
    "native override          | otlp     | DDAgentWriter                          | true          | false       | true                 | native      | true       ",
    "native override disabled | otlp     | DDAgentWriter                          | false         | false       | true                 | none        | true       ",
    "OTLP writer override     |          | OtlpWriter                             | true          | false       | true                 | none        | false      ",
    "mixed default exporter   |          | 'MultiWriter:DDAgentWriter,OtlpWriter' | true          | false       | true                 | native      | true       ",
    "mixed OTLP exporter      | otlp     | 'MultiWriter:OtlpWriter,DDAgentWriter' | true          | false       | true                 | native      | true       ",
    "mixed native disabled    | otlp     | 'MultiWriter:OtlpWriter,DDAgentWriter' | false         | false       | true                 | none        | true       ",
    "mixed no native writer   | otlp     | 'MultiWriter:OtlpWriter,LoggingWriter' | true          | false       | true                 | none        | false      ",
    "logging writer           |          | LoggingWriter                          | true          | false       | true                 | none        | false      ",
    "unknown writer fallback  | otlp     | unknown                                | true          | false       | true                 | native      | true       ",
    "OTLP stats opt-in        | otlp     |                                        | true          | true        | true                 | otlp        | false      ",
    "mixed OTLP stats opt-in  | otlp     | 'MultiWriter:OtlpWriter,DDAgentWriter' | true          | true        | true                 | otlp        | true       ",
    "OTLP stats native off    | otlp     | DDAgentWriter                          | false         | true        | false                | otlp        | true       "
  })
  void statsAggregatorMatchesAgentHeader(
      String exporter,
      String writerType,
      boolean nativeMetrics,
      boolean spanMetrics,
      boolean agentSupportsMetrics,
      String statsWriter,
      boolean agentWriter)
      throws Exception {
    if (exporter != null) injectSysConfig(TRACE_OTEL_EXPORTER, exporter);
    if (writerType != null) injectSysConfig(WRITER_TYPE, writerType);
    injectSysConfig(TRACE_STATS_COMPUTATION_ENABLED, Boolean.toString(nativeMetrics));
    injectSysConfig(OTEL_TRACES_SPAN_METRICS_ENABLED, Boolean.toString(spanMetrics));
    Config config = Config.get();

    try (JavaTestHttpServer agent = tracesAgent()) {
      DDAgentFeaturesDiscovery discovery = mock(DDAgentFeaturesDiscovery.class);
      when(discovery.getTraceEndpoint()).thenReturn("v0.4/traces");
      when(discovery.supportsMetrics()).thenReturn(agentSupportsMetrics);
      SharedCommunicationObjects comm = new SharedCommunicationObjects();
      comm.agentUrl = HttpUrl.get(agent.getAddress().toString());
      comm.setFeaturesDiscovery(discovery);
      comm.createRemaining(config);

      MetricsAggregator aggregator =
          MetricsAggregatorFactory.createMetricsAggregator(config, comm, HealthMetrics.NO_OP);
      try (Writer writer =
          WriterFactory.createWriter(
              config, comm, mock(Sampler.class), null, HealthMetrics.NO_OP)) {
        if ("none".equals(statsWriter)) {
          assertInstanceOf(NoOpMetricsAggregator.class, aggregator);
        } else {
          assertEquals(
              "otlp".equals(statsWriter),
              readField(
                  assertInstanceOf(ClientStatsAggregator.class, aggregator),
                  "otlpStatsExportEnabled"));
        }
        Writer[] writers =
            writer instanceof MultiWriter
                ? (Writer[]) readField(writer, "writers")
                : new Writer[] {writer};
        boolean sentToAgent = false;
        for (Writer child : writers) {
          if (child instanceof DDAgentWriter) {
            assertTrue(onlyApi(child).sendSerializedTraces(emptyV04Payload()).success());
            assertEquals(
                "otlp".equals(statsWriter)
                    || ("native".equals(statsWriter) && agentSupportsMetrics),
                "true"
                    .equals(
                        agent.getLastRequest().getHeaders().get("Datadog-Client-Computed-Stats")));
            sentToAgent = true;
          }
        }
        assertEquals(agentWriter, sentToAgent);
      } finally {
        aggregator.close();
      }
    }
  }

  @Test
  void registersAgentSamplerAsResponseListener() throws Exception {
    try (JavaTestHttpServer agent = tracesAgent()) {
      RateByServiceTraceSampler agentRateSampler = mock(RateByServiceTraceSampler.class);
      Sampler sampler = mock(Sampler.class);
      when(sampler.agentSampler()).thenReturn(agentRateSampler);

      try (Writer writer = createDDAgentWriter(agent, sampler)) {
        DDAgentApi api = onlyApi(writer);
        api.sendSerializedTraces(emptyV04Payload());

        verify(agentRateSampler).onResponse(anyString(), any());
      }
    }
  }

  @Test
  void registersCustomSamplerImplementingRemoteResponseListener() throws Exception {
    try (JavaTestHttpServer agent = tracesAgent()) {
      CustomListenerSampler sampler = mock(CustomListenerSampler.class);
      when(sampler.agentSampler()).thenReturn(null);

      try (Writer writer = createDDAgentWriter(agent, sampler)) {
        DDAgentApi api = onlyApi(writer);
        api.sendSerializedTraces(emptyV04Payload());

        verify(sampler).onResponse(anyString(), any());
      }
    }
  }

  private interface CustomListenerSampler extends Sampler, RemoteResponseListener {}

  @Test
  void skipsResponseListenerRegistrationWhenNoAgentSampler() throws Exception {
    try (JavaTestHttpServer agent = tracesAgent()) {
      Sampler sampler = mock(Sampler.class);
      when(sampler.agentSampler()).thenReturn(null);

      try (Writer writer = createDDAgentWriter(agent, sampler)) {
        DDAgentApi api = onlyApi(writer);
        RemoteApi.Response response = api.sendSerializedTraces(emptyV04Payload());

        verify(sampler).agentSampler();
        // No listener was registered, so a response with a body is handled without error.
        assertTrue(response.success());
      }
    }
  }

  private static JavaTestHttpServer tracesAgent() {
    return JavaTestHttpServer.httpServer(s ->
        s.handlers(h ->
            h.put("v0.4/traces", api -> api.getResponse().status(200).send("{\"hello\":{}}"))));
  }

  private static Writer createDDAgentWriter(JavaTestHttpServer agent, Sampler sampler)
      throws Exception {
    Config config = mock(Config.class);
    stubPrioritization(config, Prioritization.FAST_LANE);

    DDAgentFeaturesDiscovery discovery = mock(DDAgentFeaturesDiscovery.class);
    when(discovery.getTraceEndpoint()).thenReturn("v0.4/traces");

    SharedCommunicationObjects sharedComm = new SharedCommunicationObjects();
    sharedComm.agentUrl = HttpUrl.get(agent.getAddress().toString());
    sharedComm.setFeaturesDiscovery(discovery);
    sharedComm.createRemaining(config);

    return WriterFactory.createWriter(
        config, sharedComm, sampler, null, HealthMetrics.NO_OP, "DDAgentWriter");
  }

  private static DDAgentApi onlyApi(Writer writer) {
    return (DDAgentApi) ((RemoteWriter) writer).getApis().iterator().next();
  }

  private static Payload emptyV04Payload() {
    return new TraceMapperV0_4().newPayload().withBody(0, ByteBuffer.allocate(0));
  }

  private static Response buildHttpResponse(
      boolean hasEvpProxy, boolean evpProxySupportsCompression, HttpUrl agentUrl) {
    List<String> endpoints = new ArrayList<>();
    if (hasEvpProxy && evpProxySupportsCompression) {
      endpoints.add(DDAgentFeaturesDiscovery.V4_EVP_PROXY_ENDPOINT);
    } else if (hasEvpProxy) {
      endpoints.add(DDAgentFeaturesDiscovery.V2_EVP_PROXY_ENDPOINT);
    } else {
      endpoints.add(DDAgentFeaturesDiscovery.V04_ENDPOINT);
    }

    StringBuilder endpointsJson = new StringBuilder("[");
    for (int i = 0; i < endpoints.size(); i++) {
      if (i > 0) endpointsJson.append(",");
      endpointsJson.append("\"").append(endpoints.get(i)).append("\"");
    }
    endpointsJson.append("]");
    String json = "{\"version\":\"7.40.0\",\"endpoints\":" + endpointsJson + "}";

    return new Response.Builder()
        .code(200)
        .message("OK")
        .protocol(Protocol.HTTP_1_1)
        .request(new Request.Builder().url(agentUrl.resolve("/info")).build())
        .body(ResponseBody.create(MediaType.parse("application/json"), json))
        .build();
  }

  private static Response buildHttpResponseNotOk(HttpUrl agentUrl) {
    return new Response.Builder()
        .code(500)
        .message("ERROR")
        .protocol(Protocol.HTTP_1_1)
        .request(new Request.Builder().url(agentUrl.resolve("/info")).build())
        .body(ResponseBody.create(MediaType.parse("application/json"), ""))
        .build();
  }

  private static Object readField(Object instance, String fieldName) throws Exception {
    Field field = instance.getClass().getDeclaredField(fieldName);
    field.setAccessible(true);
    return field.get(instance);
  }

  @TableTest({
    "scenario                    | prioritization | limit | unlimited | expectedLimit",
    "configured limit            | FAST_LANE      | 20000 | false     | 20000        ",
    "zero turns the budget off   | FAST_LANE      | 0     | true      | 0            ",
    "ensure trace doesn't use it | ENSURE_TRACE   | 20000 | true      | 0            "
  })
  void testSpanBudgetFollowsConfig(
      Prioritization prioritization, int limit, boolean unlimited, long expectedLimit) {
    Config config = mock(Config.class);
    when(config.getTraceWriterSpanBudget()).thenReturn(limit);
    HealthMetrics healthMetrics = mock(HealthMetrics.class);

    SpanBudget budget = WriterFactory.spanBudget(prioritization, config, healthMetrics);

    assertEquals(unlimited, budget.isUnlimited());
    if (!unlimited) {
      assertEquals(expectedLimit, budget.limit());
    }
    verify(healthMetrics).onSpanBudget(budget);
  }

  @Test
  void testOtlpWriterHasAReportedSpanBudgetWhenTheConfiguredPrioritizationDoesNotUseOne() {
    // OTLP always uses FAST_LANE, so ENSURE_TRACE in the config must not take its budget away, and
    // the factory reports the budget the OTLP writer actually uses
    Config config = otlpConfig();
    stubPrioritization(config, Prioritization.ENSURE_TRACE);
    HealthMetrics healthMetrics = mock(HealthMetrics.class);

    OtlpWriter writer =
        (OtlpWriter)
            WriterFactory.createWriter(config, null, null, null, healthMetrics, "OtlpWriter");

    SpanBudget otlpBudget = writer.traceProcessingWorker.spanBudget();
    assertFalse(otlpBudget.isUnlimited());
    assertEquals(20000, otlpBudget.limit());
    verify(healthMetrics).onSpanBudget(otlpBudget);
    writer.close();
  }

  @Test
  void testEachWriterOfAMultiWriterHasItsOwnSpanBudget() throws Exception {
    Config config = otlpConfig();
    stubPrioritization(config, Prioritization.FAST_LANE);

    MultiWriter writer =
        (MultiWriter)
            WriterFactory.createWriter(
                config, null, null, null, HealthMetrics.NO_OP, "MultiWriter:OtlpWriter,OtlpWriter");

    Writer[] writers = (Writer[]) readField(writer, "writers");
    SpanBudget stalled = ((OtlpWriter) writers[0]).traceProcessingWorker.spanBudget();
    SpanBudget healthy = ((OtlpWriter) writers[1]).traceProcessingWorker.spanBudget();
    assertNotSame(stalled, healthy);
    // a stalled writer fills its own budget ...
    while (stalled.tryAdmitKept(800)) {}
    // ... and the other still admits kept traces
    assertTrue(healthy.tryAdmitKept(800));
    writer.close();
  }

  private static Config otlpConfig() {
    Config config = mock(Config.class);
    when(writerConfig(config).flushInterval()).thenReturn(1.0f);
    when(config.getOtlpTracesEndpoint()).thenReturn("http://otel-collector:4318/v1/traces");
    when(config.getOtlpTracesHeaders()).thenReturn(new HashMap<>());
    Properties properties = new Properties();
    properties.setProperty(OTLP_TRACES_PROTOCOL, OtlpConfig.Protocol.HTTP_PROTOBUF.name());
    properties.setProperty(OTLP_TRACES_COMPRESSION, OtlpConfig.Compression.NONE.name());
    properties.setProperty(OTLP_TRACES_TIMEOUT, "5000");
    when(config.getOtlpTracesConfig()).thenReturn(Config.get(properties).getOtlpTracesConfig());
    when(config.getTraceWriterSpanBudget()).thenReturn(20000);
    return config;
  }

  @TableTest({
    "scenario        | type         | expected    ",
    "upper case      | ENSURE_TRACE | ENSURE_TRACE",
    "lower case      | fast_lane    | FAST_LANE   ",
    "slash separator | ensure/trace | ENSURE_TRACE",
    "unknown         | bogus        | FAST_LANE   "
  })
  void testPrioritizationParsing(String type, Prioritization expected) {
    Config config = mock(Config.class);
    when(writerConfig(config).prioritizationType()).thenReturn(type);

    assertEquals(expected, WriterFactory.prioritization(config));
  }

  private static void stubPrioritization(Config config, Prioritization prioritization) {
    when(writerConfig(config).prioritizationType()).thenReturn(prioritization.name());
  }

  /** The writer settings of a mock config, a mock itself, stubbed on first call. */
  private static WriterConfig writerConfig(Config config) {
    WriterConfig writer = config.getWriterConfig();
    if (writer == null) {
      writer = mock(WriterConfig.class);
      when(config.getWriterConfig()).thenReturn(writer);
    }
    return writer;
  }
}
