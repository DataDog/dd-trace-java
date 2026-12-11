package com.datadog.profiling.controller.openjdk;

import static com.datadog.profiling.controller.ProfilingSupport.isNativeMethodSampleAvailable;
import static com.datadog.profiling.controller.ProfilingSupport.isObjectAllocationSampleAvailable;
import static com.datadog.profiling.controller.ProfilingSupport.isOldObjectSampleAvailable;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_ALLOCATION_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_AUXILIARY_TYPE;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_AUXILIARY_TYPE_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DATADOG_PROFILER_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_HEAP_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_TEMPLATE_OVERRIDE_FILE;
import static datadog.trace.api.profiling.DatadogProfilerConfig.DATADOG_PROFILER_CONFIG_DESC;
import static datadog.trace.api.profiling.JfrProfilerConfig.JFR_PROFILER_CONFIG_DESC;
import static datadog.trace.api.profiling.ProfilingConfig.PROFILING_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.datadog.profiling.controller.ControllerContext;
import com.datadog.profiling.controller.jfr.JfpTestResources;
import com.datadog.profiling.utils.ProfilingMode;
import datadog.config.ConfigGroupKey;
import datadog.config.test.TestConfigs;
import datadog.environment.JavaVirtualMachine;
import datadog.trace.api.profiling.DatadogProfilerConfig;
import datadog.trace.api.profiling.JfrProfilerConfig;
import datadog.trace.api.profiling.ProfilingConfig;
import datadog.trace.api.profiling.RecordingData;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Properties;
import jdk.jfr.Recording;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class OpenJdkControllerTest {

  private static final String TEST_NAME = "recording name";

  @BeforeAll
  static void setupSpec() {
    assumeFalse(JavaVirtualMachine.isJ9());
  }

  @Test
  public void testCreateContinuousRecording() throws Exception {
    Properties props = getConfigProperties();
    props.put(PROFILING_DATADOG_PROFILER_ENABLED, "false");

    ConfigProvider configProvider = ConfigProvider.withPropertiesOverride(props);

    OpenJdkController controller =
        new OpenJdkController(profiling(props), ddprof(props), jfr(props), configProvider);
    RecordingData data =
        controller.createRecording(TEST_NAME, new ControllerContext().snapshot()).stop();
    assertTrue(data instanceof OpenJdkRecordingData);
    try (final Recording recording = ((OpenJdkRecordingData) data).getRecording()) {
      assertEquals(TEST_NAME, recording.getName());
      assertEquals(controller.getMaxSize(), recording.getMaxSize());
      assertEquals(OpenJdkController.RECORDING_MAX_AGE, recording.getMaxAge());
    }
  }

  @Test
  public void testHeapProfilerIsDisabledOnUnsupportedVersion() throws Exception {
    Properties props = getConfigProperties();

    ConfigProvider configProvider = ConfigProvider.withPropertiesOverride(props);

    OpenJdkController controller =
        new OpenJdkController(profiling(props), ddprof(props), jfr(props), configProvider);
    RecordingData data =
        controller.createRecording(TEST_NAME, new ControllerContext().snapshot()).stop();
    assertTrue(data instanceof OpenJdkRecordingData);
    try (final Recording recording = ((OpenJdkRecordingData) data).getRecording()) {
      assertEquals(
          isOldObjectSampleAvailable(),
          Boolean.parseBoolean(recording.getSettings().get("jdk.OldObjectSample#enabled")));
    }
  }

  @Test
  public void testHeapProfilerIsStillOverriddenOnUnsupportedVersion() throws Exception {
    Properties props = getConfigProperties();

    ConfigProvider configProvider = ConfigProvider.withPropertiesOverride(props);

    OpenJdkController controller =
        new OpenJdkController(
            templateOverride(props, JfpTestResources.overridesOldObjectSample()),
            ddprof(props),
            jfr(props),
            configProvider);
    RecordingData data =
        controller.createRecording(TEST_NAME, new ControllerContext().snapshot()).stop();
    assertTrue(data instanceof OpenJdkRecordingData);
    try (final Recording recording = ((OpenJdkRecordingData) data).getRecording()) {
      if (!isOldObjectSampleAvailable()) {
        assertEquals(
            true, Boolean.parseBoolean(recording.getSettings().get("jdk.OldObjectSample#enabled")));
      }
    }
  }

  @Test
  public void testHeapProfilerIsStillOverriddenThroughConfig() throws Exception {
    Properties props = getConfigProperties();
    props.put(PROFILING_HEAP_ENABLED, "true");
    // Disable ddprof so OldObjectSample is not proactively disabled
    props.put(PROFILING_DATADOG_PROFILER_ENABLED, "false");

    ConfigProvider configProvider = ConfigProvider.withPropertiesOverride(props);

    OpenJdkController controller =
        new OpenJdkController(profiling(props), ddprof(props), jfr(props), configProvider);
    try (final Recording recording =
        ((OpenJdkRecordingData)
                controller.createRecording(TEST_NAME, new ControllerContext().snapshot()).stop())
            .getRecording()) {
      // On JVMs where OldObjectSample is not available (e.g. Java 8), explicitly enabling heap
      // profiling has no effect — the event cannot be safely enabled.
      assertEquals(
          isOldObjectSampleAvailable(),
          Boolean.parseBoolean(recording.getSettings().get("jdk.OldObjectSample#enabled")));
    }
  }

  @Test
  public void testAllocationProfilerIsDisabledOnUnsupportedVersion() throws Exception {
    Properties props = getConfigProperties();

    ConfigProvider configProvider = ConfigProvider.withPropertiesOverride(props);

    OpenJdkController controller =
        new OpenJdkController(profiling(props), ddprof(props), jfr(props), configProvider);
    RecordingData data =
        controller.createRecording(TEST_NAME, new ControllerContext().snapshot()).stop();
    assertTrue(data instanceof OpenJdkRecordingData);
    try (final Recording recording = ((OpenJdkRecordingData) data).getRecording()) {
      if (isObjectAllocationSampleAvailable()) {
        assertEquals(
            false,
            Boolean.parseBoolean(
                recording.getSettings().get("jdk.ObjectAllocationInNewTLAB#enabled")));
        assertEquals(
            false,
            Boolean.parseBoolean(
                recording.getSettings().get("jdk.ObjectAllocationOutsideTLAB#enabled")));
        assertEquals(
            true,
            Boolean.parseBoolean(
                recording.getSettings().get("jdk.ObjectAllocationSample#enabled")));
      } else {
        assertEquals(
            false,
            Boolean.parseBoolean(
                recording.getSettings().get("jdk.ObjectAllocationInNewTLAB#enabled")));
        assertEquals(
            false,
            Boolean.parseBoolean(
                recording.getSettings().get("jdk.ObjectAllocationOutsideTLAB#enabled")));
        assertEquals(
            false,
            Boolean.parseBoolean(
                recording.getSettings().get("jdk.ObjectAllocationSample#enabled")));
      }
    }
  }

  @Test
  public void testAllocationProfilerIsStillOverriddenOnUnsupportedVersion() throws Exception {
    Properties props = getConfigProperties();
    ConfigProvider configProvider = ConfigProvider.withPropertiesOverride(props);

    OpenJdkController controller =
        new OpenJdkController(
            templateOverride(props, JfpTestResources.overridesObjectAllocation()),
            ddprof(props),
            jfr(props),
            configProvider);
    RecordingData data =
        controller.createRecording(TEST_NAME, new ControllerContext().snapshot()).stop();
    assertTrue(data instanceof OpenJdkRecordingData);
    try (final Recording recording = ((OpenJdkRecordingData) data).getRecording()) {
      if (!isObjectAllocationSampleAvailable()) {
        assertEquals(
            true,
            Boolean.parseBoolean(
                recording.getSettings().get("jdk.ObjectAllocationInNewTLAB#enabled")));
        assertEquals(
            true,
            Boolean.parseBoolean(
                recording.getSettings().get("jdk.ObjectAllocationOutsideTLAB#enabled")));
      }
    }
  }

  @Test
  public void testAllocationProfilerIsStillOverriddenThroughConfig() throws Exception {
    Properties props = getConfigProperties();
    props.put(PROFILING_ALLOCATION_ENABLED, "true");

    ConfigProvider configProvider = ConfigProvider.withPropertiesOverride(props);

    OpenJdkController controller =
        new OpenJdkController(profiling(props), ddprof(props), jfr(props), configProvider);
    try (final Recording recording =
        ((OpenJdkRecordingData)
                controller.createRecording(TEST_NAME, new ControllerContext().snapshot()).stop())
            .getRecording()) {
      if (!isObjectAllocationSampleAvailable()) {
        assertEquals(
            true,
            Boolean.parseBoolean(
                recording.getSettings().get("jdk.ObjectAllocationInNewTLAB#enabled")));
        assertEquals(
            true,
            Boolean.parseBoolean(
                recording.getSettings().get("jdk.ObjectAllocationOutsideTLAB#enabled")));
      }
    }
  }

  @Test
  public void testNativeProfilerIsDisabledOnUnsupportedVersion() throws Exception {
    assumeFalse(isNativeMethodSampleAvailable());
    Properties props = getConfigProperties();

    ConfigProvider configProvider = ConfigProvider.withPropertiesOverride(props);

    OpenJdkController controller =
        new OpenJdkController(profiling(props), ddprof(props), jfr(props), configProvider);
    RecordingData data =
        controller.createRecording(TEST_NAME, new ControllerContext().snapshot()).stop();
    assertTrue(data instanceof OpenJdkRecordingData);
    try (final Recording recording = ((OpenJdkRecordingData) data).getRecording()) {
      assertFalse(
          Boolean.parseBoolean(recording.getSettings().get("jdk.NativeMethodSample#enabled")));
    }
  }

  @Test
  public void testNativeProfilerIsStillOverriddenOnUnsupportedVersion() throws Exception {
    Properties props = getConfigProperties();

    ConfigProvider configProvider = ConfigProvider.withPropertiesOverride(props);

    OpenJdkController controller =
        new OpenJdkController(profiling(props), ddprof(props), jfr(props), configProvider);
    RecordingData data =
        controller.createRecording(TEST_NAME, new ControllerContext().snapshot()).stop();
    assertTrue(data instanceof OpenJdkRecordingData);
    try (final Recording recording = ((OpenJdkRecordingData) data).getRecording()) {
      if (!isNativeMethodSampleAvailable()) {
        assertTrue(
            Boolean.parseBoolean(recording.getSettings().get("jdk.NativeMethodSample#enabled")));
      }
    }
  }

  @Test
  public void testOldObjectSampleDisabledWhenDdprofMemleakActive() throws Exception {
    Properties props = getConfigProperties();
    props.put(PROFILING_DATADOG_PROFILER_ENABLED, "true");

    ConfigProvider configProvider = ConfigProvider.withPropertiesOverride(props);

    ControllerContext context = new ControllerContext();
    context.setDatadogProfilerEnabled(true);
    context.setDatadogProfilingModes(EnumSet.of(ProfilingMode.MEMLEAK));

    OpenJdkController controller =
        new OpenJdkController(profiling(props), ddprof(props), jfr(props), configProvider);
    try (final Recording recording =
        ((OpenJdkRecordingData) controller.createRecording(TEST_NAME, context.snapshot()).stop())
            .getRecording()) {
      assertFalse(Boolean.parseBoolean(recording.getSettings().get("jdk.OldObjectSample#enabled")));
    }
  }

  @Test
  public void testUnifiedFlagDisabledTurnsOffOldObjectSample() throws Exception {
    Properties props = getConfigProperties();
    props.put(PROFILING_HEAP_ENABLED, "false");

    ConfigProvider configProvider = ConfigProvider.withPropertiesOverride(props);

    OpenJdkController controller =
        new OpenJdkController(profiling(props), ddprof(props), jfr(props), configProvider);
    RecordingData data =
        controller.createRecording(TEST_NAME, new ControllerContext().snapshot()).stop();
    assertTrue(data instanceof OpenJdkRecordingData);
    try (final Recording recording = ((OpenJdkRecordingData) data).getRecording()) {
      assertFalse(
          Boolean.parseBoolean(recording.getSettings().get("jdk.OldObjectSample#enabled")),
          "OldObjectSample should be disabled when unified live heap flag is false");
    }
  }

  private static ProfilingConfig templateOverride(Properties props, String file) {
    props.put(PROFILING_TEMPLATE_OVERRIDE_FILE, file);
    return profiling(props);
  }

  private static ProfilingConfig profiling(Properties props) {
    return load(props, PROFILING_CONFIG_DESC);
  }

  private static DatadogProfilerConfig ddprof(Properties props) {
    return load(props, DATADOG_PROFILER_CONFIG_DESC);
  }

  private static JfrProfilerConfig jfr(Properties props) {
    return load(props, JFR_PROFILER_CONFIG_DESC);
  }

  private static <G> G load(Properties props, ConfigGroupKey<G> key) {
    TestConfigs.Builder builder = TestConfigs.builder();
    for (String name : props.stringPropertyNames()) {
      builder.set(
          "DD_" + name.replace('.', '_').replace('-', '_').toUpperCase(Locale.ROOT),
          props.getProperty(name));
    }
    return builder.build().load(key);
  }

  private static Properties getConfigProperties() {
    Properties props = new Properties();
    // make sure the async profiler is not force-enabled
    props.put(PROFILING_AUXILIARY_TYPE, PROFILING_AUXILIARY_TYPE_DEFAULT);
    props.put(PROFILING_DATADOG_PROFILER_ENABLED, "false");
    return props;
  }
}
