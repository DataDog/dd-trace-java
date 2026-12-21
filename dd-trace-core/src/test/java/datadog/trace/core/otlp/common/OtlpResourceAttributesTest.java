package datadog.trace.core.otlp.common;

import static datadog.trace.api.config.OtlpConfig.METRICS_OTEL_CONTAINER_IDENTITY;
import static datadog.trace.core.otlp.common.OtlpResourceAttributes.metricsResourceAttributes;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import datadog.trace.api.Config;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

/** Tests for {@link OtlpResourceAttributes#metricsResourceAttributes}. */
class OtlpResourceAttributesTest {

  private static final String POD_UID = "2b308a1a-ce47-4c71-a201-5e6f637107c4";
  private static final String CONTAINER_ID =
      "3726184226f5d3147c25fdeab5b60097e378e8a720503a5e19ecfdf29f869860";

  private static Map<String, Object> attrs(Object... keyValues) {
    Map<String, Object> map = new LinkedHashMap<>();
    for (int i = 0; i < keyValues.length; i += 2) {
      map.put((String) keyValues[i], keyValues[i + 1]);
    }
    return map;
  }

  @Test
  void podUidAndContainerIdentityAreAdded() {
    assertEquals(
        attrs("k8s.pod.uid", POD_UID, "k8s.container.name", "app", "container.id", CONTAINER_ID),
        metricsResourceAttributes(emptyMap(), POD_UID, "app", CONTAINER_ID, 0));
  }

  @Test
  void cgroupInodeWhenContainerIdIsUnknown() {
    assertEquals(
        attrs("k8s.pod.uid", POD_UID, "datadog.container.cgroup_inode", 19971L),
        metricsResourceAttributes(emptyMap(), POD_UID, null, null, 19971L));
  }

  @Test
  void containerIdIsPreferredToCgroupInode() {
    assertEquals(
        attrs("container.id", CONTAINER_ID),
        metricsResourceAttributes(emptyMap(), null, null, CONTAINER_ID, 19971L));
  }

  @Test
  void onlyPodUidWhenIdentityIsPod() {
    Properties properties = new Properties();
    properties.setProperty(METRICS_OTEL_CONTAINER_IDENTITY, "pod");

    // holds on any host; the pod UID, when this JVM has one, is the only attribute left
    Map<String, Object> attributes = metricsResourceAttributes(Config.get(properties));

    assertFalse(attributes.containsKey("k8s.container.name"));
    assertFalse(attributes.containsKey("container.id"));
    assertFalse(attributes.containsKey("datadog.container.cgroup_inode"));
  }

  @Test
  void nothingWhenIdentityIsNone() {
    Properties properties = new Properties();
    properties.setProperty(METRICS_OTEL_CONTAINER_IDENTITY, "none");

    assertEquals(attrs(), metricsResourceAttributes(Config.get(properties)));
  }

  @Test
  void podUidAloneIsAdded() {
    assertEquals(
        attrs("k8s.pod.uid", POD_UID),
        metricsResourceAttributes(emptyMap(), POD_UID, null, null, 0));
  }

  @Test
  void nothingWhenOutsideAContainer() {
    assertEquals(attrs(), metricsResourceAttributes(emptyMap(), null, null, null, 0));
  }

  @Test
  void emptyValuesAreSkipped() {
    assertEquals(attrs(), metricsResourceAttributes(emptyMap(), "", "", "", 0));
    // an empty container ID counts as unknown: the cgroup inode is sent instead
    assertEquals(
        attrs("datadog.container.cgroup_inode", 19971L),
        metricsResourceAttributes(emptyMap(), null, null, "", 19971L));
  }

  @TableTest({
    "scenario                    | userKey           ",
    "user pod UID is kept        | k8s.pod.uid       ",
    "user container name is kept | k8s.container.name",
    "user container ID is kept   | container.id      "
  })
  void userGlobalTagIsNeverOverridden(String userKey) {
    Map<String, Object> attributes =
        metricsResourceAttributes(
            singletonMap(userKey, "user-value"), POD_UID, "app", CONTAINER_ID, 0);

    assertFalse(attributes.containsKey(userKey));
    assertEquals(2, attributes.size());
  }

  @Test
  void userCgroupInodeIsKept() {
    assertEquals(
        attrs("k8s.pod.uid", POD_UID),
        metricsResourceAttributes(
            singletonMap("datadog.container.cgroup_inode", "user-value"),
            POD_UID,
            null,
            null,
            19971L));
  }

  @Test
  void userContainerIdSuppressesCgroupInode() {
    assertEquals(
        attrs("k8s.pod.uid", POD_UID),
        metricsResourceAttributes(
            singletonMap("container.id", "user-value"), POD_UID, null, null, 19971L));
  }
}
