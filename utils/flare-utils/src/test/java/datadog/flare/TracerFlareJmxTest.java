package datadog.flare;

import static datadog.trace.api.config.GeneralConfig.TELEMETRY_JMX_ENABLED;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.Config;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.lang.management.ManagementFactory;
import javax.management.MBeanServer;
import javax.management.ObjectName;
import okhttp3.HttpUrl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(1)
class TracerFlareJmxTest {
  static final ObjectName MBEAN_NAME = createMBeanName();

  final MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();

  TracerFlareService tracerFlareService;

  @AfterEach
  void cleanup() {
    if (tracerFlareService != null) {
      tracerFlareService.close();
    }
  }

  private static ObjectName createMBeanName() {
    try {
      return new ObjectName("datadog.flare:type=TracerFlare");
    } catch (javax.management.MalformedObjectNameException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private void createTracerFlareService() {
    tracerFlareService =
        new TracerFlareService(
            Config.get(),
            null, // okHttpClient - not needed for JMX test
            HttpUrl.get("http://localhost:8126"));
  }

  @Test
  @WithConfig(key = TELEMETRY_JMX_ENABLED, value = "true")
  void tracerFlareMBeanIsRegisteredWhenTelemetryJmxIsEnabled() {
    createTracerFlareService();

    assertTrue(mbs.isRegistered(MBEAN_NAME));
  }

  @Test
  @WithConfig(key = TELEMETRY_JMX_ENABLED, value = "false")
  void tracerFlareMBeanIsNotRegisteredWhenTelemetryJmxIsDisabled() {
    createTracerFlareService();

    assertFalse(mbs.isRegistered(MBEAN_NAME));
  }

  @Test
  @WithConfig(key = TELEMETRY_JMX_ENABLED, value = "true")
  void tracerFlareMBeanOperationsWorkWhenJmxIsEnabled() throws Exception {
    createTracerFlareService();

    String fileList = (String) mbs.invoke(MBEAN_NAME, "listFlareFiles", null, null);

    assertTrue(mbs.isRegistered(MBEAN_NAME));
    assertNotNull(fileList);
    assertTrue(fileList.contains("flare_info.txt"));
    assertTrue(fileList.contains("tracer_version.txt"));
    assertTrue(fileList.contains("initial_config.txt"));
  }
}
