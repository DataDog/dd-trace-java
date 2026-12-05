package datadog.trace.core.otlp.common;

import static datadog.communication.ddagent.TracerVersion.TRACER_VERSION;
import static datadog.trace.api.config.GeneralConfig.ENV;
import static datadog.trace.api.config.GeneralConfig.EXPERIMENTAL_PROPAGATE_PROCESS_TAGS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.SERVICE_NAME;
import static datadog.trace.api.config.GeneralConfig.TAGS;
import static datadog.trace.api.config.GeneralConfig.TRACE_OTEL_SEMANTICS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.VERSION;
import static datadog.trace.api.config.OtlpConfig.OTEL_TRACES_SPAN_METRICS_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_REPORT_HOSTNAME;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.datadogResourceAttributes;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.metricsResourceAttributes;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.traceResourceAttributes;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.WireFormat;
import datadog.json.JsonMapper;
import datadog.trace.api.Config;
import datadog.trace.api.ProcessTags;
import datadog.trace.api.TagMap;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Tests for {@link OtlpResourceJson#buildResourceFragment}, mirroring {@link OtlpResourceProtoTest}
 * to keep the proto and JSON encoders in parity.
 */
class OtlpResourceJsonTest {

  private static final String POD_UID = "2b308a1a-ce47-4c71-a201-5e6f637107c4";

  // ── test data ─────────────────────────────────────────────────────────────

  private static Properties props(String... keyValues) {
    Properties props = new Properties();
    for (int i = 0; i < keyValues.length; i += 2) {
      props.setProperty(keyValues[i], keyValues[i + 1]);
    }
    return props;
  }

  private static Map<String, String> buildMap(String... keyValues) {
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i < keyValues.length; i += 2) {
      map.put(keyValues[i], keyValues[i + 1]);
    }
    return map;
  }

  private static Map<String, Object> attrs(String... keyValues) {
    Map<String, Object> map = new LinkedHashMap<>();
    for (int i = 0; i < keyValues.length; i += 2) {
      map.put(keyValues[i], keyValues[i + 1]);
    }
    map.put("telemetry.sdk.name", "datadog");
    map.put("telemetry.sdk.version", TRACER_VERSION);
    map.put("telemetry.sdk.language", "java");
    return map;
  }

  @AfterEach
  void resetProcessTags() {
    ProcessTags.reset(Config.get());
  }

  static Stream<Arguments> resourceFragmentCases() {
    return Stream.of(
        Arguments.of(
            "service not set, no env, no version, no tags",
            props(),
            attrs("service.name", Config.get().getServiceName())),
        Arguments.of(
            "custom service name, no env, no version, no tags",
            props(SERVICE_NAME, "my-service"),
            attrs("service.name", "my-service")),
        Arguments.of(
            "env set to empty string",
            props(SERVICE_NAME, "my-service", ENV, ""),
            attrs("service.name", "my-service")),
        Arguments.of(
            "env set to non-empty value",
            props(SERVICE_NAME, "my-service", ENV, "prod"),
            attrs("service.name", "my-service", "deployment.environment.name", "prod")),
        Arguments.of(
            "version set to empty string",
            props(SERVICE_NAME, "my-service", VERSION, ""),
            attrs("service.name", "my-service")),
        Arguments.of(
            "version set to non-empty value",
            props(SERVICE_NAME, "my-service", VERSION, "1.0.0"),
            attrs("service.name", "my-service", "service.version", "1.0.0")),
        Arguments.of(
            "tags as comma-separated key:value pairs",
            props(SERVICE_NAME, "my-service", TAGS, "region:us-east,team:platform"),
            attrs(
                "service.name", "my-service",
                "region", "us-east",
                "team", "platform")),
        Arguments.of(
            "report-hostname enabled",
            props(SERVICE_NAME, "my-service", TRACE_REPORT_HOSTNAME, "true"),
            attrs("service.name", "my-service", "host.name", Config.get().getHostName())),
        Arguments.of(
            "service, env, version, and tags all set",
            props(
                SERVICE_NAME,
                "my-service",
                ENV,
                "staging",
                VERSION,
                "2.0.0",
                TAGS,
                "region:eu-west,"
                    + "service:ignored-service,"
                    + "env:ignored-env,"
                    + "version:ignored-version,"
                    + "SERVICE:ignored-service,"
                    + "ENV:ignored-env,"
                    + "VERSION:ignored-version,"
                    + "service.name:ignored-service,"
                    + "deployment.environment.name:ignored-env,"
                    + "service.version:ignored-version,"
                    + "SERVICE.NAME:ignored-service,"
                    + "DEPLOYMENT.ENVIRONMENT.NAME:ignored-env,"
                    + "SERVICE.VERSION:ignored-version,"
                    + "telemetry.sdk.name:ignored-sdk,"
                    + "telemetry.sdk.version:ignored-version,"
                    + "telemetry.sdk.language:ignored-language,"
                    + "datadog.sdk.semantics:ignored-semantics,"
                    + "_dd.sdk.otlp_export:ignored-export"),
            attrs(
                "service.name", "my-service",
                "deployment.environment.name", "staging",
                "service.version", "2.0.0",
                "region", "eu-west")));
  }

  // ── tests ─────────────────────────────────────────────────────────────────

  @ParameterizedTest(name = "{0}")
  @MethodSource("resourceFragmentCases")
  void testBuildResourceFragment(
      String caseName, Properties properties, Map<String, Object> expectedAttributes)
      throws IOException {
    Config config = Config.get(properties);
    String fragment = OtlpResourceJson.buildResourceFragment(config, Collections.emptyMap());

    Map<String, Object> actualAttributes = parseResourceAttributes(fragment);
    assertEquals(expectedAttributes, actualAttributes, "For case: " + caseName);
  }

  /**
   * On the OTLP path the export-mode marker is a resource attribute and is always {@code "true"} --
   * reaching this encoder means the payload is leaving over OTLP.
   */
  @Test
  void traceResourceAttributesCarryOtlpExportMarker() throws IOException {
    Config config = Config.get(props(SERVICE_NAME, "my-service"));

    Map<String, Object> attributes =
        parseResourceAttributes(
            OtlpResourceJson.buildResourceFragment(config, traceResourceAttributes(config)));

    assertEquals("true", attributes.get("_dd.sdk.otlp_export"));
  }

  @Test
  void usesOtelSdkSemanticsWhenEnabled() throws IOException {
    Config config = Config.get(props(TRACE_OTEL_SEMANTICS_ENABLED, "true"));

    Map<String, Object> attributes =
        parseResourceAttributes(
            OtlpResourceJson.buildResourceFragment(config, traceResourceAttributes(config)));

    assertEquals("otel", attributes.get("datadog.sdk.semantics"));
  }

  /** The datadog-attrs variant carries {@code datadog.runtime_id}; the plain variant omits it. */
  @Test
  void datadogResourceAttributesVariantCarriesRuntimeId() throws IOException {
    Config config = Config.get(props(SERVICE_NAME, "my-service"));

    Map<String, Object> withDatadog =
        parseResourceAttributes(
            OtlpResourceJson.buildResourceFragment(config, datadogResourceAttributes(config)));
    Map<String, Object> plain =
        parseResourceAttributes(
            OtlpResourceJson.buildResourceFragment(config, Collections.emptyMap()));

    assertTrue(
        withDatadog.containsKey("datadog.runtime_id"),
        "datadog-attrs variant carries datadog.runtime_id");
    assertEquals(
        config.getRuntimeId(),
        withDatadog.get("datadog.runtime_id"),
        "runtime id matches the config value");
    assertFalse(plain.containsKey("datadog.runtime_id"), "plain variant omits datadog.runtime_id");
  }

  @Test
  void datadogResourceAttributesOverrideCollidingGlobalProcessTag() throws IOException {
    Config config =
        Config.get(
            props(
                SERVICE_NAME,
                "my-service",
                TAGS,
                "datadog.process_tags:user-value",
                EXPERIMENTAL_PROPAGATE_PROCESS_TAGS_ENABLED,
                "true"));
    ProcessTags.reset(config);
    ProcessTags.addTag("entrypoint.name", "app");
    ProcessTags.addTag("entrypoint.type", "web");

    Map<String, Object> withDatadog =
        parseResourceAttributes(
            OtlpResourceJson.buildResourceFragment(config, datadogResourceAttributes(config)));

    Object processTags = withDatadog.get("datadog.process_tags");
    assertTrue(processTags instanceof List, "datadog.process_tags is a single arrayValue");
    assertEquals(ProcessTags.getTagsAsStringList(), processTags);
  }

  @Test
  void statsComputedVariantCarriesMarker() throws IOException {
    Config withMetrics =
        Config.get(props(SERVICE_NAME, "my-service", OTEL_TRACES_SPAN_METRICS_ENABLED, "true"));
    Config withoutMetrics = Config.get(props(SERVICE_NAME, "my-service"));

    Map<String, Object> withMarker =
        parseResourceAttributes(
            OtlpResourceJson.buildResourceFragment(
                withMetrics, traceResourceAttributes(withMetrics)));
    Map<String, Object> without =
        parseResourceAttributes(
            OtlpResourceJson.buildResourceFragment(
                withoutMetrics, traceResourceAttributes(withoutMetrics)));

    assertEquals(
        "true", withMarker.get("_dd.stats_computed"), "marker present when stats computed");
    assertFalse(without.containsKey("_dd.stats_computed"), "marker absent when stats not computed");
    assertEquals("datadog", without.get("datadog.sdk.semantics"));
    assertEquals("true", without.get("_dd.sdk.otlp_export"));
  }

  /** Snapshot global tags are named like span attributes, by the configured semantics. */
  @Test
  void snapshotGlobalTagsFollowConfiguredSemantics() throws IOException {
    // a TagMap stores either spelling under the Datadog name
    TagMap globalTags =
        TagMap.fromMapImmutable(buildMap("http.request.method", "GET", "team", "core"));

    Map<String, Object> otel =
        parseResourceAttributes(
            OtlpResourceJson.buildResourceFragment(
                Config.get(props(TRACE_OTEL_SEMANTICS_ENABLED, "true")),
                globalTags,
                Collections.emptyMap()));
    assertEquals("GET", otel.get("http.request.method"));
    assertEquals("core", otel.get("team"));

    Map<String, Object> datadog =
        parseResourceAttributes(
            OtlpResourceJson.buildResourceFragment(
                Config.get(props(TRACE_OTEL_SEMANTICS_ENABLED, "false")),
                globalTags,
                Collections.emptyMap()));
    assertEquals("GET", datadog.get("http.method"));
    assertNull(datadog.get("http.request.method"));
    assertEquals("core", datadog.get("team"));
  }

  @Test
  void metricsResourceAttributesCarryPodUidAndContainerIdentity() throws IOException {
    Config config = Config.get(props(SERVICE_NAME, "my-service"));

    Map<String, Object> attributes =
        parseResourceAttributes(
            OtlpResourceJson.buildResourceFragment(
                config,
                metricsResourceAttributes(config.getGlobalTags(), POD_UID, "app", null, 19971L)));

    assertEquals(POD_UID, attributes.get("k8s.pod.uid"));
    assertEquals("app", attributes.get("k8s.container.name"));
    assertEquals(19971L, attributes.get("datadog.container.cgroup_inode"));
    assertFalse(attributes.containsKey("container.id"));
  }

  /** The logs resource stays vendor-neutral: no Kubernetes or container identity is added. */
  @Test
  void logsResourceCarriesNoContainerIdentity() throws IOException {
    Map<String, Object> logs = parseResourceAttributes(OtlpResourceJson.RESOURCE_FRAGMENT);

    // built without extra attributes, whatever the host
    assertEquals(
        parseResourceAttributes(
            OtlpResourceJson.buildResourceFragment(Config.get(), Collections.emptyMap())),
        logs);
    assertFalse(logs.containsKey("k8s.pod.uid"));
    assertFalse(logs.containsKey("k8s.container.name"));
    assertFalse(logs.containsKey("container.id"));
    assertFalse(logs.containsKey("datadog.container.cgroup_inode"));
  }

  @Test
  void cannedFragmentsMatchTheirProtoCounterparts() throws IOException {
    Map<String, String> globalTags = singletonMap("team", "checkout");
    assertEquals(
        parseResourceAttributesFromProto(OtlpResourceProto.RESOURCE_MESSAGE),
        parseResourceAttributes(OtlpResourceJson.RESOURCE_FRAGMENT));
    assertEquals(
        parseResourceAttributesFromProto(OtlpResourceProto.metricsResourceMessage()),
        parseResourceAttributes(OtlpResourceJson.metricsResourceFragment()));
    assertEquals(
        parseResourceAttributesFromProto(OtlpResourceProto.RESOURCE_MESSAGE_WITH_DATADOG_ATTRS),
        parseResourceAttributes(OtlpResourceJson.RESOURCE_FRAGMENT_WITH_DATADOG_ATTRS));
    assertEquals(
        parseResourceAttributesFromProto(OtlpResourceProto.buildTraceResourceMessage(globalTags)),
        parseResourceAttributes(OtlpResourceJson.buildTraceResourceFragment(globalTags)));
  }

  // ── parsing helpers ───────────────────────────────────────────────────────

  @SuppressWarnings("unchecked")
  private static Map<String, Object> parseResourceAttributes(String fragment) throws IOException {
    Map<String, Object> resource = JsonMapper.fromJsonToMap(fragment);
    List<Object> attributes = (List<Object>) resource.get("attributes");

    Map<String, Object> result = new LinkedHashMap<>();
    for (Object attribute : attributes) {
      Map<String, Object> keyValue = (Map<String, Object>) attribute;
      Map<String, Object> value = (Map<String, Object>) keyValue.get("value");
      String key = (String) keyValue.get("key");
      assertFalse(result.containsKey(key), "duplicate resource attribute key: " + key);
      result.put(key, readAnyValue(value));
    }
    return result;
  }

  @SuppressWarnings("unchecked")
  private static Object readAnyValue(Map<String, Object> value) {
    if (value.containsKey("arrayValue")) {
      Map<String, Object> arrayValue = (Map<String, Object>) value.get("arrayValue");
      List<Object> elements = (List<Object>) arrayValue.get("values");
      List<String> strings = new ArrayList<>();
      for (Object element : elements) {
        strings.add((String) readAnyValue((Map<String, Object>) element));
      }
      return strings;
    }
    if (value.containsKey("intValue")) {
      // int64 values are encoded as decimal strings, per the OTLP JSON encoding spec
      return Long.parseLong((String) value.get("intValue"));
    }
    return value.get("stringValue");
  }

  private static Map<String, Object> parseResourceAttributesFromProto(byte[] bytes)
      throws IOException {
    com.google.protobuf.CodedInputStream outer =
        com.google.protobuf.CodedInputStream.newInstance(bytes);
    outer.readTag();
    com.google.protobuf.CodedInputStream resource = outer.readBytes().newCodedInput();

    Map<String, Object> attributes = new LinkedHashMap<>();
    while (!resource.isAtEnd()) {
      resource.readTag();
      com.google.protobuf.CodedInputStream kv = resource.readBytes().newCodedInput();
      kv.readTag();
      String key = kv.readString();
      kv.readTag();
      com.google.protobuf.CodedInputStream av = kv.readBytes().newCodedInput();
      attributes.put(key, readAnyValueFromProto(av));
    }
    return attributes;
  }

  private static Object readAnyValueFromProto(com.google.protobuf.CodedInputStream av)
      throws IOException {
    int tag = av.readTag();
    if (WireFormat.getTagFieldNumber(tag) == 5) { // array_value
      com.google.protobuf.CodedInputStream arrayValue = av.readBytes().newCodedInput();
      List<String> values = new ArrayList<>();
      while (!arrayValue.isAtEnd()) {
        arrayValue.readTag(); // ArrayValue.values (field 1, repeated AnyValue)
        values.add((String) readAnyValueFromProto(arrayValue.readBytes().newCodedInput()));
      }
      return values;
    }
    if (WireFormat.getTagFieldNumber(tag) == 3) { // int_value
      return av.readInt64();
    }
    return av.readString(); // string_value (field 1)
  }
}
