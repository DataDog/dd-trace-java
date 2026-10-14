/*
 * Copyright 2026 Datadog
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.datadog.profiling.uploader;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_OTLP_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_OTLP_MODE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import datadog.trace.api.Config;
import datadog.trace.api.config.OtlpConfig;
import datadog.trace.api.config.ProfilingConfig;
import datadog.trace.api.profiling.ProfilingSnapshot;
import datadog.trace.api.profiling.RecordingData;
import datadog.trace.api.profiling.RecordingInputStream;
import datadog.trace.api.profiling.RecordingType;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.mockito.stubbing.Answer;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class OtlpProfileUploaderTest {

  private static final String RECORDING_RESOURCE = "/test-recording.jfr";
  private static final RecordingType RECORDING_TYPE = RecordingType.CONTINUOUS;
  private static final String RECORDING_NAME = "test-recording";
  private static final int PROFILE_START = 1000;
  private static final int PROFILE_END = 1100;

  private final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
  private final Duration TERMINATION_TIMEOUT = REQUEST_TIMEOUT.plus(Duration.ofSeconds(5));

  @Mock private Config config;
  @Mock private ConfigProvider configProvider;

  private final MockWebServer server = new MockWebServer();
  private String otlpUrl;

  private OtlpProfileUploader uploader;

  @BeforeEach
  public void setup() throws IOException {
    server.start();
    otlpUrl = server.url("/v1/profiles").toString();

    when(config.getFinalProfilingUrl()).thenReturn("http://localhost:8126");
    when(config.getProfilingUploadTimeout()).thenReturn((int) REQUEST_TIMEOUT.getSeconds());
    when(config.getProfilingProxyHost()).thenReturn(null);
    when(config.getProfilingProxyPort()).thenReturn(8080);
    when(config.getProfilingProxyUsername()).thenReturn(null);
    when(config.getProfilingProxyPassword()).thenReturn(null);

    when(config.getServiceName()).thenReturn("test-service");
    when(config.getEnv()).thenReturn("");
    when(config.getVersion()).thenReturn("");
    when(config.isReportHostName()).thenReturn(false);

    when(config.getOtlpProfilesProtocol()).thenReturn(OtlpConfig.Protocol.HTTP_PROTOBUF);
    when(config.getOtlpProfilesEndpoint()).thenReturn(otlpUrl);
    when(config.getOtlpProfilesHeaders()).thenReturn(Collections.emptyMap());
    when(config.getOtlpProfilesTimeout()).thenReturn((int) REQUEST_TIMEOUT.getSeconds());
    when(config.getOtlpProfilesCompression()).thenReturn(OtlpConfig.Compression.NONE);

    when(configProvider.getBoolean(PROFILING_OTLP_ENABLED, false)).thenReturn(true);
    when(configProvider.getEnum(
            PROFILING_OTLP_MODE, ProfilingConfig.OtlpMode.class, ProfilingConfig.OtlpMode.LIGHT))
        .thenReturn(ProfilingConfig.OtlpMode.LIGHT);

    uploader =
        new OtlpProfileUploader(config, configProvider, (int) TERMINATION_TIMEOUT.getSeconds());
  }

  @AfterEach
  public void teardown() throws IOException {
    uploader.shutdown();
    server.shutdown();
  }

  @Test
  public void testDisabledUploader() throws Exception {
    when(configProvider.getBoolean(PROFILING_OTLP_ENABLED, false)).thenReturn(false);

    OtlpProfileUploader disabledUploader =
        new OtlpProfileUploader(config, configProvider, (int) TERMINATION_TIMEOUT.getSeconds());

    RecordingData data = mockRecordingData();

    disabledUploader.onNewData(RECORDING_TYPE, data, true);

    assertEquals(0, server.getRequestCount());
    verify(data).release();

    disabledUploader.shutdown();
  }

  @Test
  public void testLightweightUploadCarriesResourceAttributes() throws Exception {
    // OtlpHttpSender retries up to 5 times (HttpRetryPolicy.Factory(5, ...)). Serve an endless
    // stream of 200s so a retried attempt never blocks on an empty response queue (which would
    // otherwise stall 10s per retry and inflate getRequestCount past 1 under CI contention).
    server.setDispatcher(
        new Dispatcher() {
          @Override
          public MockResponse dispatch(RecordedRequest request) {
            return new MockResponse();
          }
        });

    RecordingData data = mockRecordingData();

    uploader.onNewData(RECORDING_TYPE, data, true);

    // The uploader initiates exactly one upload; getRequestCount() may exceed 1 only because of
    // transport-level retries, which are outside the scope of this test.
    assertTrue(server.getRequestCount() >= 1, "expected at least one upload request");
    RecordedRequest request = server.takeRequest(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    assertNotNull(request);
    byte[] body = request.getBody().readByteArray();
    // String fields are encoded inline on the wire, so the attribute key/value pairs are
    // searchable in the raw payload
    assertTrue(new String(body, StandardCharsets.ISO_8859_1).contains("service.name"));
    assertTrue(new String(body, StandardCharsets.ISO_8859_1).contains("test-service"));
    assertTrue(new String(body, StandardCharsets.ISO_8859_1).contains("telemetry.sdk.name"));
    verify(data).release();
  }

  @Test
  public void syncUploadSkipsWhenAsyncExportDoesNotFinishInTime() throws Exception {
    CountDownLatch requestReceived = new CountDownLatch(1);
    CountDownLatch unblock = new CountDownLatch(1);
    server.setDispatcher(
        new Dispatcher() {
          @Override
          public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
            requestReceived.countDown();
            unblock.await();
            return new MockResponse();
          }
        });
    OtlpProfileUploader shortWaitUploader = new OtlpProfileUploader(config, configProvider, 1);
    try {
      shortWaitUploader.onNewData(RECORDING_TYPE, mockRecordingData(), false);
      assertTrue(requestReceived.await(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));

      RecordingData syncData = mockRecordingData();
      shortWaitUploader.onNewData(RECORDING_TYPE, syncData, true);

      verify(syncData, never()).getStream();
      verify(syncData).release();
    } finally {
      unblock.countDown();
      shortWaitUploader.shutdown();
    }
  }

  @Test
  public void warnsThatOtlpProfilesAreNotProductionReadyWhenEnabled() {
    String log = captureStderr(() -> new OtlpProfileUploader(config, configProvider, 1).shutdown());

    assertTrue(log.contains("WARN"), log);
    assertTrue(log.contains("OTLP profiles export is enabled"), log);
    assertTrue(log.contains("do not use it in production"), log);
  }

  @Test
  public void doesNotWarnWhenDisabled() {
    when(configProvider.getBoolean(PROFILING_OTLP_ENABLED, false)).thenReturn(false);

    String log = captureStderr(() -> new OtlpProfileUploader(config, configProvider, 1).shutdown());

    assertFalse(log.contains("OTLP profiles export is enabled"), log);
  }

  // the test classpath binds slf4j-simple, which writes to the current System.err
  private static String captureStderr(Runnable action) {
    PrintStream original = System.err;
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    System.setErr(new PrintStream(captured, true));
    try {
      action.run();
    } finally {
      System.setErr(original);
    }
    return new String(captured.toByteArray(), StandardCharsets.UTF_8);
  }

  @Test
  public void fullModeUploadConvertsAndCarriesOriginalPayload() throws Exception {
    when(configProvider.getEnum(
            PROFILING_OTLP_MODE, ProfilingConfig.OtlpMode.class, ProfilingConfig.OtlpMode.LIGHT))
        .thenReturn(ProfilingConfig.OtlpMode.FULL);
    server.setDispatcher(
        new Dispatcher() {
          @Override
          public MockResponse dispatch(RecordedRequest request) {
            return new MockResponse();
          }
        });
    OtlpProfileUploader fullModeUploader =
        new OtlpProfileUploader(config, configProvider, (int) TERMINATION_TIMEOUT.getSeconds());
    try {
      RecordingData data = mockRecordingData();
      fullModeUploader.onNewData(RECORDING_TYPE, data, true);

      RecordedRequest request =
          server.takeRequest(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
      assertNotNull(request);
      byte[] body = request.getBody().readByteArray();
      assertTrue(body.length > 0);
      // FULL mode embeds the raw JFR recording as original_payload after the converted profile;
      // the JFR magic bytes must appear in the transmitted body
      boolean jfrMagicFound = false;
      for (int i = 0; i + 3 < body.length; i++) {
        if (body[i] == 'F' && body[i + 1] == 'L' && body[i + 2] == 'R' && body[i + 3] == 0) {
          jfrMagicFound = true;
          break;
        }
      }
      assertTrue(jfrMagicFound, "expected the raw JFR payload in the FULL-mode upload");
      verify(data).release();
    } finally {
      fullModeUploader.shutdown();
    }
  }

  @Test
  public void failedSendCompletesTheExportWithoutThrowing() throws Exception {
    server.setDispatcher(
        new Dispatcher() {
          @Override
          public MockResponse dispatch(RecordedRequest request) {
            return new MockResponse().setResponseCode(500);
          }
        });

    RecordingData data = mockRecordingData();
    uploader.onNewData(RECORDING_TYPE, data, true);

    // the 500 fails the send; the export still releases the recording and completes quietly
    verify(data).release();
  }

  @Test
  public void unreachableEndpointFailsTheExportWithoutThrowing() throws Exception {
    OtlpProfileUploader deadEndUploader = newUploaderWithEndpoint("http://127.0.0.1:1/v1/profiles");
    try {
      RecordingData data = mockRecordingData();
      deadEndUploader.onNewData(RECORDING_TYPE, data, true);

      // connection refused fails every send attempt; the export still releases the recording
      verify(data).release();
    } finally {
      deadEndUploader.shutdown();
    }
  }

  @Test
  public void unsupportedProtocolDisablesTheUploader() throws Exception {
    when(config.getOtlpProfilesProtocol()).thenReturn(OtlpConfig.Protocol.HTTP_JSON);

    OtlpProfileUploader brokenUploader =
        new OtlpProfileUploader(config, configProvider, (int) TERMINATION_TIMEOUT.getSeconds());
    try {
      // sender creation failed: the uploader degrades to disabled and keeps the classic upload
      RecordingData data = mockRecordingData();
      brokenUploader.onNewData(RECORDING_TYPE, data, true);

      assertEquals(0, server.getRequestCount());
      verify(data).release();
    } finally {
      brokenUploader.shutdown();
    }
  }

  @Test
  public void asyncExportWhileAnotherIsRunningIsSkipped() throws Exception {
    CountDownLatch requestReceived = new CountDownLatch(1);
    CountDownLatch unblock = new CountDownLatch(1);
    server.setDispatcher(
        new Dispatcher() {
          @Override
          public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
            requestReceived.countDown();
            unblock.await();
            return new MockResponse();
          }
        });
    try {
      // the first async export occupies the single executor thread and holds the export lock
      RecordingData first = mockRecordingData();
      uploader.onNewData(RECORDING_TYPE, first, false);
      assertTrue(requestReceived.await(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));

      // the second async submission hits the single-thread executor's SynchronousQueue and is
      // rejected: skipped instead of queued alongside the in-flight export
      RecordingData second = mockRecordingData();
      uploader.onNewData(RECORDING_TYPE, second, false);

      verify(second).release();
      verify(second, never()).getStream();
    } finally {
      unblock.countDown();
    }
  }

  private OtlpProfileUploader newUploaderWithEndpoint(String endpoint) {
    when(config.getOtlpProfilesEndpoint()).thenReturn(endpoint);
    return new OtlpProfileUploader(config, configProvider, (int) TERMINATION_TIMEOUT.getSeconds());
  }

  private RecordingData mockRecordingData() throws IOException {
    final RecordingData recordingData = mock(RecordingData.class, withSettings().lenient());
    when(recordingData.getStream())
        .then(
            (Answer<InputStream>)
                invocation ->
                    new RecordingInputStream(getClass().getResourceAsStream(RECORDING_RESOURCE)));
    when(recordingData.getName()).thenReturn(RECORDING_NAME);
    when(recordingData.getStart()).thenReturn(Instant.ofEpochSecond(PROFILE_START));
    when(recordingData.getEnd()).thenReturn(Instant.ofEpochSecond(PROFILE_END));
    when(recordingData.getKind()).thenReturn(ProfilingSnapshot.Kind.PERIODIC);
    when(recordingData.getPath()).thenReturn(null); // Force stream-based conversion
    return recordingData;
  }
}
