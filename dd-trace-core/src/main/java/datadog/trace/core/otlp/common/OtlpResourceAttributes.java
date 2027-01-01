package datadog.trace.core.otlp.common;

import static datadog.communication.ddagent.TracerVersion.TRACER_VERSION;
import static datadog.trace.api.DDTags.SDK_OTLP_EXPORT;
import static datadog.trace.api.config.OtlpConfig.ContainerIdentity.POD;
import static datadog.trace.bootstrap.otlp.common.OtlpAttributeVisitor.LONG_ATTRIBUTE;
import static datadog.trace.bootstrap.otlp.common.OtlpAttributeVisitor.STRING_ARRAY_ATTRIBUTE;
import static datadog.trace.bootstrap.otlp.common.OtlpAttributeVisitor.STRING_ATTRIBUTE;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyMap;
import datadog.common.container.ContainerInfo;
import datadog.trace.api.Config;
import datadog.trace.api.ProcessTags;
import datadog.trace.api.TagMap;
import datadog.trace.api.config.OtlpConfig.ContainerIdentity;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import javax.annotation.Nullable;

/**
 * Enumerates the resource attributes shared by the proto and JSON "resource.proto" encoders.
 */
public final class OtlpResourceAttributes {
  private OtlpResourceAttributes() {
  }

  /**
   * Returns the vendor-neutral resource attributes that every OTLP export carries, before the
   * signal-specific {@code datadog.*} and {@code _dd.*} attributes.
   */
  public static Map<String, String> resourceAttributes(Config config) {
    Map<String, String> attributes = new LinkedHashMap<>();
    visitResourceAttributes(config, config.getGlobalTags(), emptyMap(), (key, value) -> attributes.put(
        key,
        String.valueOf(value)
    ));
    return attributes;
  }

  /**
   * Prefix applied to {@code datadog.runtime_id} and process-tag resource attributes.
   */
  private static final String DATADOG_PREFIX = "datadog.";
  /**
   * Marks that the Agent should not recompute trace metrics from the exported spans.
   */
  private static final String STATS_COMPUTED_KEY = "_dd.stats_computed";
  private static final String SDK_SEMANTICS_KEY = "datadog.sdk.semantics";
  static final String K8S_POD_UID_KEY = "k8s.pod.uid";
  static final String K8S_CONTAINER_NAME_KEY = "k8s.container.name";
  static final String CONTAINER_ID_KEY = "container.id";
  /**
   * The cgroup inode the Agent maps back to the container when its ID is unknown (cgroup v2).
   */
  static final String CGROUP_INODE_KEY = DATADOG_PREFIX + "container.cgroup_inode";
  private static final Set<String> IGNORED_GLOBAL_TAGS = new HashSet<>(
      asList(
          "service",
          "env",
          "version",
          "service.name",
          "deployment.environment.name",
          "service.version",
          "telemetry.sdk.name",
          "telemetry.sdk.version",
          "telemetry.sdk.language",
          SDK_SEMANTICS_KEY,
          SDK_OTLP_EXPORT
      )
  );

  /**
   * Returns the OTLP attribute type of a resource attribute {@code value}: a {@link String}, except
   * {@code datadog.process_tags}, a {@code List<String>}, and {@code
   * datadog.container.cgroup_inode}, a {@link Long}.
   */
  static int attributeType(Object value) {
    if (value instanceof List) {
      return STRING_ARRAY_ATTRIBUTE;
    }
    if (value instanceof Long) {
      return LONG_ATTRIBUTE;
    }
    return STRING_ATTRIBUTE;
  }

  /**
   * Visits each resource attribute; see {@link #attributeType(Object)} for the value types.
   *
   * <p>{@code globalTags} (none when null) are the trace's from its config snapshot, so the trace
   * resource follows remote config tag changes, or {@code config.getGlobalTags()} for the others. A
   * {@link TagMap} holds known tags under their Datadog name, so its tags are named like span
   * attributes: by their OpenTelemetry name under OTel semantics, else their Datadog name.
   */
  static void visitResourceAttributes(
      Config config,
      Map<String, ?> globalTags,
      Map<String, Object> extraAttributes,
      BiConsumer<String, Object> visitor
  ) {
    String serviceName = config.getServiceName();
    String env = config.getEnv();
    String version = config.getVersion();

    visitor.accept("service.name", serviceName);
    if (!env.isEmpty()) {
      visitor.accept("deployment.environment.name", env);
    }
    if (!version.isEmpty()) {
      visitor.accept("service.version", version);
    }
    if (config.isReportHostName()) {
      String hostName = config.getHostName();
      if (hostName != null && !hostName.isEmpty()) {
        visitor.accept("host.name", hostName);
      }
    }
    visitor.accept("telemetry.sdk.name", "datadog");
    visitor.accept("telemetry.sdk.version", TRACER_VERSION);
    visitor.accept("telemetry.sdk.language", "java");

    if (globalTags instanceof TagMap) {
      boolean otelSemantics = config.isTraceOtelSemanticsEnabled();
      ((TagMap) globalTags)
        .forEach(entry -> visitGlobalTag(
            otelSemantics ? entry.openTelemetryTag() : entry.tag(),
            entry.stringValue(),
            extraAttributes,
            visitor
        ));
    } else if (globalTags != null) {
      globalTags.forEach((key, value) -> visitGlobalTag(
          key,
          String.valueOf(value),
          extraAttributes,
          visitor
      ));
    }

    extraAttributes.forEach(visitor);
  }

  /**
   * Visits a global tag unless it is one of the canonical attributes above (compared ignoring case)
   * or one of the {@code extraAttributes} (compared exactly), which win over global tags. The
   * metrics extras from {@link #metricsResourceAttributes(Map, String, String, String, long)} are
   * the exception: they are built without any key the user already set as a global tag, so there
   * the user's value wins.
   */
  private static void visitGlobalTag(
      String key,
      String value,
      Map<String, Object> extraAttributes,
      BiConsumer<String, Object> visitor
  ) {
    // ignore global tags replaced by canonical or extra resource attributes
    if (!IGNORED_GLOBAL_TAGS.contains(key.toLowerCase(Locale.ROOT))
        && !extraAttributes.containsKey(key)) {
      visitor.accept(key, value);
    }
  }

  private static final String PROCESS_TAGS_KEY = DATADOG_PREFIX + "process_tags";

  /**
   * Builds the extra resource attributes for the OTLP trace export: the {@code _dd.stats_computed}
   * marker when the SDK is computing OTLP span metrics, so a downstream Agent does not recompute
   * them from the exported spans; {@code datadog.sdk.semantics}, recording whether the SDK applied
   * Datadog or OTel semantics; and {@code _dd.sdk.otlp_export}, which is always {@code "true"} here
   * because reaching this encoder means the payload is leaving over OTLP.
   */
  static Map<String, Object> traceResourceAttributes(Config config) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put(
        "datadog.sdk.semantics",
        config.isTraceOtelSemanticsEnabled() ? "otel" : "datadog"
    );
    attributes.put(SDK_OTLP_EXPORT, "true");
    if (config.isOtelTracesSpanMetricsEnabled()) {
      attributes.put(STATS_COMPUTED_KEY, "true");
    }
    return attributes;
  }

  /**
   * Builds the extra resource attributes for the OTLP metrics export: the Kubernetes pod UID and
   * the container identity, so the Agent can add the pod and container tags. See {@link
   * #metricsResourceAttributes(Map, String, String, String, long)}. {@link
   * Config#getMetricsOtelContainerIdentity()} can limit it to the pod UID ({@code POD}).
   */
  static Map<String, Object> metricsResourceAttributes(Config config) {
    return metricsResourceAttributes(
        config.getMetricsOtelContainerIdentity(),
        config.getGlobalTags(),
        ContainerInfo.getPodUid(),
        ContainerInfo.getContainerName(),
        ContainerInfo.get().getContainerId(),
        ContainerInfo.getFallbackCgroupInode()
    );
  }

  /**
   * Same as {@link #metricsResourceAttributes(Map, String, String, String, long)}, with the
   * container identity dropped when {@code identity} is {@code POD}.
   */
  static Map<String, Object> metricsResourceAttributes(
      ContainerIdentity identity,
      Map<String, ?> globalTags,
      @Nullable String podUid,
      @Nullable String containerName,
      @Nullable String containerId,
      long cgroupInode
  ) {
    if (identity == POD) {
      return metricsResourceAttributes(globalTags, podUid, null, null, 0);
    }
    return metricsResourceAttributes(globalTags, podUid, containerName, containerId, cgroupInode);
  }

  /**
   * Builds {@code k8s.pod.uid}, {@code k8s.container.name} and {@code container.id}, or {@code
   * datadog.container.cgroup_inode} when the container ID is unknown. An attribute the user already
   * set as a global tag under the same OTel key is left to the user's value; each attribute is
   * checked on its own.
   *
   * <p>Datadog spellings such as {@code container_id} or {@code kube_container_name} are not
   * checked. The Agent looks the container up only from the OTel keys, and copies a Datadog
   * spelling onto the metrics as a plain tag. So a user overriding the container should set {@code
   * container.id}, which the Agent then uses to find all the container tags. A user who sets {@code
   * container_id} and wants only that value should also set {@code
   * DD_METRICS_OTEL_CONTAINER_IDENTITY=pod}; otherwise the metrics also carry the {@code
   * container_id} the Agent derives from the attributes added here.
   */
  static Map<String, Object> metricsResourceAttributes(
      Map<String, ?> globalTags,
      @Nullable String podUid,
      @Nullable String containerName,
      @Nullable String containerId,
      long cgroupInode
  ) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    putUnlessUserSet(attributes, globalTags, K8S_POD_UID_KEY, podUid);
    putUnlessUserSet(attributes, globalTags, K8S_CONTAINER_NAME_KEY, containerName);
    if (hasText(containerId)) {
      putUnlessUserSet(attributes, globalTags, CONTAINER_ID_KEY, containerId);
    } else if (cgroupInode > 0
        && !globalTags.containsKey(CONTAINER_ID_KEY)
        && !globalTags.containsKey(CGROUP_INODE_KEY)) {
      attributes.put(CGROUP_INODE_KEY, cgroupInode);
    }
    return attributes;
  }

  private static void putUnlessUserSet(
      Map<String, Object> attributes,
      Map<String, ?> globalTags,
      String key,
      @Nullable String value
  ) {
    if (hasText(value) && !globalTags.containsKey(key)) {
      attributes.put(key, value);
    }
  }

  private static boolean hasText(@Nullable String value) {
    return value != null && !value.isEmpty();
  }

  static Map<String, Object> datadogResourceAttributes(Config config) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    String runtimeId = config.getRuntimeId();
    if (runtimeId != null && !runtimeId.isEmpty()) {
      attributes.put(DATADOG_PREFIX + "runtime_id", runtimeId);
    }
    // Mirrors SerializingMetricWriter's v0.6 ProcessTags shape; keep both in sync if that changes.
    List<String> processTags = ProcessTags.getTagsAsStringList();
    if (processTags != null && !processTags.isEmpty()) {
      attributes.put(PROCESS_TAGS_KEY, processTags);
    }
    return attributes;
  }
}
