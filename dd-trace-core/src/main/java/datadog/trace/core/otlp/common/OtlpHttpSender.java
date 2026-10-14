package datadog.trace.core.otlp.common;

import static datadog.communication.http.OkHttpUtils.buildHttpClient;
import static datadog.communication.http.OkHttpUtils.isPlainHttp;
import static datadog.communication.http.OkHttpUtils.sendWithRetries;
import static datadog.communication.otlp.OtlpPayload.JSON_CONTENT_TYPE;
import static datadog.trace.common.writer.RemoteApi.Response.failed;
import static datadog.trace.common.writer.RemoteApi.Response.success;

import datadog.communication.http.HttpRetryPolicy;
import datadog.communication.otlp.OtlpHttpRequestBody;
import datadog.communication.otlp.OtlpPayload;
import datadog.logging.RatelimitedLogger;
import datadog.trace.api.config.OtlpConfig.Compression;
import datadog.trace.common.writer.RemoteApi;
import datadog.trace.core.otlp.common.OtlpPartialSuccess.Format;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nullable;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Sends chunks of OTLP data over HTTP. */
public final class OtlpHttpSender implements OtlpSender {
  private static final Logger LOGGER = LoggerFactory.getLogger(OtlpHttpSender.class);
  private static final RatelimitedLogger RATELIMITED_LOGGER =
      new RatelimitedLogger(LOGGER, 5, TimeUnit.MINUTES);

  private final HttpRetryPolicy.Factory retryPolicy =
      new HttpRetryPolicy.Factory(5, 100, 2.0, true);

  private final HttpUrl url;
  private final boolean unixDomainSocket;
  private final Map<String, String> headers;
  private final boolean gzip;

  private final OkHttpClient client;

  public OtlpHttpSender(
      String endpoint,
      String signalPath,
      Map<String, String> headers,
      int timeoutMillis,
      Compression compression) {

    String unixDomainSocketPath;
    if (endpoint.startsWith("unix://")) {
      unixDomainSocketPath = endpoint.substring(7);
      this.url = HttpUrl.get("http://localhost:4318" + signalPath);
    } else {
      unixDomainSocketPath = null;
      this.url = HttpUrl.get(endpoint); // HTTP endpoint already includes signal path
    }

    this.unixDomainSocket = unixDomainSocketPath != null;

    this.headers = headers;
    this.gzip = compression == Compression.GZIP;

    this.client = buildHttpClient(isPlainHttp(url), unixDomainSocketPath, null, timeoutMillis);
  }

  @Override
  @Nullable
  public HttpUrl destination() {
    return unixDomainSocket ? null : url;
  }

  @Override
  public RemoteApi.Response send(OtlpPayload payload) {
    Request request = makeRequest(payload);
    try (okhttp3.Response response = sendWithRetries(client, retryPolicy, request)) {
      if (response.isSuccessful()) {
        if (!declaresSameContentType(response, payload.getContentType())) {
          return success(response.code()); // not an OTLP body, e.g. a proxy's HTML page
        }
        Format format =
            JSON_CONTENT_TYPE.equals(payload.getContentType()) ? Format.JSON : Format.PROTOBUF;
        return OtlpPartialSuccess.successResponse(response, format);
      }
      RATELIMITED_LOGGER.warn(
          "OTLP export to {} failed with status {}: {}",
          request.url(),
          response.code(),
          response.message());
      return failed(response.code());
    } catch (IOException e) {
      RATELIMITED_LOGGER.warn(
          "OTLP export to {} failed with exception: {}", request.url(), e.toString());
      return failed(e);
    }
  }

  /**
   * Whether the response's {@code Content-Type}, when it has one, is the request's, as OTLP
   * requires. Parameters such as {@code charset} don't count.
   */
  private static boolean declaresSameContentType(okhttp3.Response response, String requestType) {
    String header = response.header("Content-Type");
    if (header == null) {
      return true;
    }
    MediaType declared = MediaType.parse(header);
    MediaType expected = MediaType.parse(requestType);
    return declared != null
        && expected != null
        && declared.type().equalsIgnoreCase(expected.type())
        && declared.subtype().equalsIgnoreCase(expected.subtype());
  }

  @Override
  public void shutdown() {
    client.connectionPool().evictAll();
  }

  private Request makeRequest(OtlpPayload payload) {
    Request.Builder requestBuilder = new Request.Builder().url(url);
    if (gzip) {
      requestBuilder.header("Content-Encoding", "gzip").header("Transfer-Encoding", "chunked");
    }

    // add configured headers to the request
    headers.forEach(requestBuilder::addHeader);
    // after the configured headers, replacing any Accept-Encoding: stops OkHttp's transparent
    // gunzip, whose gzip header parsing the body cap doesn't bound
    requestBuilder.header("Accept-Encoding", "identity");

    return requestBuilder.post(new OtlpHttpRequestBody(payload, gzip)).build();
  }
}
