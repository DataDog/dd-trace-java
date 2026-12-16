package com.datadog.profiling.controller.ddprof;

import static datadog.trace.api.profiling.DatadogProfilerConfig.DATADOG_PROFILER_CONFIG_DESC;
import static datadog.trace.api.profiling.ProfilingConfig.PROFILING_CONFIG_DESC;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.datadog.profiling.ddprof.DatadogProfiler;
import datadog.config.test.TestConfigs;
import datadog.environment.OperatingSystem;
import datadog.libs.ddprof.DdprofLibraryLoader;
import datadog.trace.api.profiling.RecordingData;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
// Proper unused stub detection doesn't work in junit5 yet,
// see https://github.com/mockito/mockito/issues/1540
@MockitoSettings(strictness = Strictness.LENIENT)
public class DatadogProfilerOngoingRecordingTest {

  private static final String TEST_NAME = "recording name";

  @Mock private Instant start;
  @Mock private Instant end;

  private DatadogProfilerOngoingRecording ongoingRecording;

  @BeforeAll
  public static void setupAll() {
    // the Datadog profiler native library is only shipped for Linux
    assumeTrue(OperatingSystem.isLinux(), "Datadog profiler is only supported on Linux");
    // If the profiler couldn't be loaded, the reason why is saved.
    // This test assumes the profiler could be loaded.
    assertDoesNotThrow(
        () -> DdprofLibraryLoader.jvmAccess().getReasonNotLoaded(), "Profiler not available");
  }

  @BeforeEach
  public void setup() throws Exception {
    ongoingRecording =
        new DatadogProfilerOngoingRecording(
            TestConfigs.create(PROFILING_CONFIG_DESC),
            TestConfigs.create(DATADOG_PROFILER_CONFIG_DESC),
            DatadogProfiler.newInstance(
                TestConfigs.create(PROFILING_CONFIG_DESC),
                TestConfigs.create(DATADOG_PROFILER_CONFIG_DESC),
                ConfigProvider.getInstance()),
            TEST_NAME);
  }

  @AfterEach
  public void cleanup() {
    ongoingRecording.stop();
  }

  @Test
  public void testStop() {
    RecordingData data = ongoingRecording.stop();
  }

  @Test
  public void testSnapshot() {
    final RecordingData recordingData = ongoingRecording.snapshot(start);
    assertEquals(start, recordingData.getStart());

    // We got real recording so we should clean it up
    recordingData.release();
  }

  @Test
  public void testClose() {
    ongoingRecording.close();
  }
}
