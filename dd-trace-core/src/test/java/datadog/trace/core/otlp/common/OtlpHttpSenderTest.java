package datadog.trace.core.otlp.common;

import static datadog.trace.core.otlp.common.OtlpPayload.JSON_CONTENT_TYPE;
import static datadog.trace.core.otlp.common.OtlpPayload.PROTOBUF_CONTENT_TYPE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.emptyMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;

import datadog.communication.http.OkHttpUtils;
import datadog.trace.api.config.OtlpConfig.Compression;
import datadog.trace.common.writer.RemoteApi;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.function.Function;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okio.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class OtlpHttpSenderTest {

  private final OtlpHttpSender sender =
      new OtlpHttpSender(
          "http://localhost:4318/v1/traces", "/v1/traces", emptyMap(), 5_000, Compression.NONE);

  @AfterEach
  void shutdown() {
    sender.shutdown();
  }

  @Test
  void destinationIsTheConfiguredEndpoint() {
    HttpUrl destination = sender.destination();

    assertNotNull(destination);
    assertEquals("localhost", destination.host());
    assertEquals(4318, destination.port());
    assertEquals("/v1/traces", destination.encodedPath());
  }

  @Test
  void destinationIsNullOverUnixDomainSocket() {
    OtlpHttpSender unixSender =
        new OtlpHttpSender(
            "unix:///var/run/otel-collector.sock",
            "/v1/traces",
            emptyMap(),
            5_000,
            Compression.NONE);
    try {
      assertNull(unixSender.destination());
    } finally {
      unixSender.shutdown();
    }
  }

  @Test
  void successfulResponseIsReturnedAsSuccess() {
    RemoteApi.Response result = send(request -> responseBuilder(request, 200).build());

    assertTrue(result.success());
    assertEquals(200, result.status().getAsInt());
  }

  @Test
  void unsuccessfulResponseIsReturnedWithItsStatus() {
    RemoteApi.Response result = send(request -> responseBuilder(request, 500).build());

    assertFalse(result.success());
    assertEquals(500, result.status().getAsInt());
  }

  @Test
  void ioExceptionIsReturnedAsFailure() {
    IOException exception = new IOException("boom");
    try (MockedStatic<OkHttpUtils> okHttpUtils = mockStatic(OkHttpUtils.class)) {
      okHttpUtils.when(() -> OkHttpUtils.sendWithRetries(any(), any(), any())).thenThrow(exception);

      RemoteApi.Response result = sender.send(payload());

      assertFalse(result.success());
      assertEquals(exception, result.exception().orElse(null));
    }
  }

  @Test
  void grpcStatusIsIgnored() {
    RemoteApi.Response result =
        send(request ->
            responseBuilder(request, 200)
                .header("grpc-status", "14")
                .header("grpc-message", "down")
                .build());

    assertTrue(result.success());
    assertEquals(200, result.status().getAsInt());
  }

  @Test
  void protobufPartialSuccessCarriesTheRejectedCount() {
    RemoteApi.Response result =
        sendWithBody(
            OtlpPartialSuccessTest.protoResponse(5, "spans too old"), PROTOBUF_CONTENT_TYPE);

    assertTrue(result.success());
    assertEquals(200, result.status().getAsInt());
    assertEquals(5, result.rejected());
  }

  @Test
  void jsonPartialSuccessCarriesTheRejectedCount() {
    RemoteApi.Response result =
        sendWithBody(
            "{\"partialSuccess\":{\"rejectedSpans\":\"9\",\"errorMessage\":\"bad\"}}"
                .getBytes(UTF_8),
            JSON_CONTENT_TYPE);

    assertTrue(result.success());
    assertEquals(9, result.rejected());
  }

  @Test
  void bodyIsDecodedByContentType() {
    RemoteApi.Response result =
        sendWithBody(
            "{\"partialSuccess\":{\"rejectedSpans\":1}}".getBytes(UTF_8), PROTOBUF_CONTENT_TYPE);

    assertTrue(result.success());
    assertEquals(0, result.rejected());
  }

  @Test
  void gzipResponseIsDecompressedByOkHttp() throws Exception {
    MockResponse gzip =
        new MockResponse()
            .addHeader("Content-Encoding", "gzip")
            .setBody(
                new Buffer()
                    .write(
                        OtlpPartialSuccessTest.gzip(
                            "{\"partialSuccess\":{\"rejectedSpans\":\"2\"}}".getBytes(UTF_8))));

    RemoteApi.Response result = sendToServer(gzip);

    assertTrue(result.success());
    assertEquals(2, result.rejected());
  }

  /** Sends a JSON payload to a real HTTP server, answering it with the given response. */
  private static RemoteApi.Response sendToServer(MockResponse mockResponse) throws IOException {
    try (MockWebServer server = new MockWebServer()) {
      server.enqueue(mockResponse);
      server.start();
      OtlpHttpSender realSender =
          new OtlpHttpSender(
              server.url("/v1/traces").toString(),
              "/v1/traces",
              emptyMap(),
              5_000,
              Compression.NONE);
      try {
        return realSender.send(payload(JSON_CONTENT_TYPE));
      } finally {
        realSender.shutdown();
      }
    }
  }

  private RemoteApi.Response sendWithBody(byte[] body, String contentType) {
    try (MockedStatic<OkHttpUtils> okHttpUtils = mockStatic(OkHttpUtils.class)) {
      okHttpUtils
          .when(() -> OkHttpUtils.sendWithRetries(any(), any(), any()))
          .thenAnswer(invocation ->
              responseBuilder(invocation.getArgument(2), 200)
                  .body(ResponseBody.create(MediaType.get(contentType), body))
                  .build());
      return sender.send(payload(contentType));
    }
  }

  private RemoteApi.Response send(Function<Request, Response> responder) {
    try (MockedStatic<OkHttpUtils> okHttpUtils = mockStatic(OkHttpUtils.class)) {
      okHttpUtils
          .when(() -> OkHttpUtils.sendWithRetries(any(), any(), any()))
          .thenAnswer(invocation -> responder.apply(invocation.getArgument(2)));
      return sender.send(payload());
    }
  }

  private static OtlpPayload payload() {
    return payload(PROTOBUF_CONTENT_TYPE);
  }

  private static OtlpPayload payload(String contentType) {
    return new OtlpPayload(ByteBuffer.wrap(new byte[] {1, 2, 3}), contentType);
  }

  private static Response.Builder responseBuilder(Request request, int code) {
    return new Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(code == 200 ? "OK" : "Server Error")
        .body(ResponseBody.create(MediaType.get("text/plain"), ""));
  }
}
