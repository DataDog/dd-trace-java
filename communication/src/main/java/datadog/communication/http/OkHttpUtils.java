package datadog.communication.http;

import static datadog.communication.http.SocketUtils.discoverApmSocket;
import static datadog.trace.api.AgentUrls.toHttpUrl;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.MINUTES;
import datadog.common.container.ContainerInfo;
import datadog.common.socket.NamedPipeSocketFactory;
import datadog.common.socket.UnixDomainSocketFactory;
import datadog.environment.SystemProperties;
import datadog.trace.api.Config;
import datadog.trace.util.AgentProxySelector;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;
import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.ConnectionSpec;
import okhttp3.Credentials;
import okhttp3.Dispatcher;
import okhttp3.EventListener;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;
import okio.GzipSink;
import okio.Okio;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class OkHttpUtils {
  private static final Logger log = LoggerFactory.getLogger(OkHttpUtils.class);
  private static final String DATADOG_META_LANG = "Datadog-Meta-Lang";
  private static final String DATADOG_META_LANG_VERSION = "Datadog-Meta-Lang-Version";
  private static final String DATADOG_META_LANG_INTERPRETER = "Datadog-Meta-Lang-Interpreter";
  private static final String DATADOG_META_LANG_INTERPRETER_VENDOR =
      "Datadog-Meta-Lang-Interpreter-Vendor";
  public static final String DATADOG_CONTAINER_ID = ContainerInfo.DATADOG_CONTAINER_ID;
  static final String DATADOG_ENTITY_ID = ContainerInfo.DATADOG_ENTITY_ID;
  static final String DATADOG_EXTERNAL_ENV = ContainerInfo.DATADOG_EXTERNAL_ENV;
  public static final String DATADOG_CONTAINER_TAGS_HASH = "Datadog-Container-Tags-Hash";
  private static final String DD_API_KEY = "DD-API-KEY";
  private static final String JAVA_VERSION =
      SystemProperties.getOrDefault("java.version", "unknown");
  private static final String JAVA_VM_NAME =
      SystemProperties.getOrDefault("java.vm.name", "unknown");
  private static final String JAVA_VM_VENDOR =
      SystemProperties.getOrDefault("java.vm.vendor", "unknown");
  private static final long KEEP_ALIVE_MINUTES = 3;

  public static OkHttpClient buildHttpClient(final HttpUrl url, final long timeoutMillis) {
    return buildHttpClient(isPlainHttp(url), null, null, timeoutMillis);
  }

  public static OkHttpClient buildHttpClient(
      final boolean isPlainHttp,
      final String unixDomainSocketPath,
      final String namedPipe,
      final long timeoutMillis
  ) {
    return buildHttpClient(
        unixDomainSocketPath,
        Config.get().isJdkSocketEnabled(),
        namedPipe,
        null,
        isPlainHttp,
        false,
        null,
        null,
        null,
        null,
        null,
        null,
        timeoutMillis,
        Config.get().isAgentConfiguredUsingDefault()
    );
  }

  public static OkHttpClient buildHttp2Client(
      final boolean isPlainHttp,
      final String unixDomainSocketPath,
      final String namedPipe,
      final long timeoutMillis
  ) {
    return buildHttpClient(
        unixDomainSocketPath,
        Config.get().isJdkSocketEnabled(),
        namedPipe,
        null,
        isPlainHttp,
        true,
        null,
        null,
        null,
        null,
        null,
        null,
        timeoutMillis,
        Config.get().isAgentConfiguredUsingDefault()
    );
  }

  public static OkHttpClient buildHttpClient(
      final Config config,
      final Dispatcher dispatcher,
      final HttpUrl url,
      final Boolean retryOnConnectionFailure,
      final Integer maxRunningRequests,
      final String proxyHost,
      final Integer proxyPort,
      final String proxyUsername,
      final String proxyPassword,
      final long timeoutMillis
  ) {
    return buildHttpClient(
        discoverApmSocket(config),
        config.isJdkSocketEnabled(),
        config.getAgentNamedPipe(),
        dispatcher,
        isPlainHttp(url),
        false,
        retryOnConnectionFailure,
        maxRunningRequests,
        proxyHost,
        proxyPort,
        proxyUsername,
        proxyPassword,
        timeoutMillis,
        config.isAgentConfiguredUsingDefault()
    );
  }

  public abstract static class CustomListener extends EventListener {
  }

  private static OkHttpClient buildHttpClient(
      final String unixDomainSocketPath,
      final boolean useJdkUnixDomainSocket,
      final String namedPipe,
      final Dispatcher dispatcher,
      final boolean isPlainHttp,
      final boolean isHttp2,
      final Boolean retryOnConnectionFailure,
      final Integer maxRunningRequests,
      final String proxyHost,
      final Integer proxyPort,
      final String proxyUsername,
      final String proxyPassword,
      final long timeoutMillis,
      final boolean agentConfiguredUsingDefault
  ) {
    final OkHttpClient.Builder builder = new OkHttpClient.Builder();

    try {
      builder.eventListenerFactory(call -> {
        Request request = call.request();
        CustomListener listener = request.tag(CustomListener.class);
        return listener != null ? listener : EventListener.NONE;
      });
    } catch (NoSuchMethodError e) {
      // A workaround for OKHTTP instrumentation tests
      // where the version of OKHTTP conflicts with the one used in this module.
      // This should never happen in "real life" as OKHTTP classes
      // used by the tracer core are relocated to a different package
    }

    builder
      .connectTimeout(timeoutMillis, MILLISECONDS)
      .writeTimeout(timeoutMillis, MILLISECONDS)
      .readTimeout(timeoutMillis, MILLISECONDS)
      .proxySelector(AgentProxySelector.INSTANCE)
      .dispatcher(
          dispatcher != null ? dispatcher : new Dispatcher(RejectingExecutorService.INSTANCE)
      );

    if (unixDomainSocketPath != null) {
      builder.socketFactory(
          new UnixDomainSocketFactory(
              new File(unixDomainSocketPath),
              useJdkUnixDomainSocket,
              agentConfiguredUsingDefault
          )
      );
      log.debug("Using UnixDomainSocket as http transport");
    } else if (namedPipe != null) {
      builder
        .socketFactory(new NamedPipeSocketFactory(namedPipe))
        // the factory opens the pipe whatever the address, so one address means one attempt to
        // open the pipe per connection rather than one per resolved address
        .dns(hostname -> Collections.singletonList(InetAddress.getLoopbackAddress()))
        .addNetworkInterceptor(OkHttpUtils::closeNamedPipeAfterExchange);
      log.debug("Using NamedPipe as http transport");
    }

    if (isPlainHttp) {
      // force clear text when using http to avoid failures for JVMs without TLS
      builder.connectionSpecs(Collections.singletonList(ConnectionSpec.CLEARTEXT));
    }

    if (isHttp2) {
      if (isPlainHttp) {
        builder.protocols(Collections.singletonList(Protocol.H2_PRIOR_KNOWLEDGE));
      } else {
        builder.protocols(Arrays.asList(Protocol.HTTP_2, Protocol.HTTP_1_1));
      }
    }

    if (retryOnConnectionFailure != null) {
      builder.retryOnConnectionFailure(retryOnConnectionFailure);
    }

    if (maxRunningRequests != null) {
      builder.connectionPool(new ConnectionPool(maxRunningRequests, KEEP_ALIVE_MINUTES, MINUTES));
    }

    if (proxyHost != null) {
      builder.proxy(new Proxy(Proxy.Type.HTTP, new InetSocketAddress(proxyHost, proxyPort)));
      if (proxyUsername != null) {
        builder.proxyAuthenticator((route, response) -> {
          final String credential =
              Credentials.basic(proxyUsername, proxyPassword == null ? "" : proxyPassword);

          return response
            .request()
            .newBuilder()
            .header("Proxy-Authorization", credential)
            .build();
        });
      }
    }

    OkHttpClient client = builder.build();

    if (maxRunningRequests != null) {
      client.dispatcher().setMaxRequests(maxRunningRequests);
      // We are mainly talking to the same(ish) host so we need to raise this limit
      client.dispatcher().setMaxRequestsPerHost(maxRunningRequests);
    }

    return client;
  }

  /**
   * Uses each HTTP/1.1 named pipe connection for one exchange. NamedPipeSocket can't time out a
   * read, so the health check OkHttp runs before reusing a connection can block forever. This runs
   * for every exchange, so it also covers a retry or redirect, which reuses its connection without
   * returning it to the pool.
   */
  private static Response closeNamedPipeAfterExchange(Interceptor.Chain chain) throws IOException {
    Request request = chain.request();
    if (chain.connection().protocol() == Protocol.HTTP_1_1) {
      request = request.newBuilder().header("Connection", "close").build();
    }
    return chain.proceed(request);
  }

  /**
   * Prepares a request to the local Datadog Agent.
   */
  public static Request.Builder prepareRequest(final HttpUrl url, Map<String, String> headers) {
    return prepareRequest(url, headers, ContainerInfo.get(), true);
  }

  /**
   * Prepares a request to the local Datadog Agent, or directly to the Datadog intake when {@code
   * agentless}. Origin detection headers are only added when {@code url} targets the local Datadog
   * Agent, so a user-configured endpoint never receives them.
   */
  public static Request.Builder prepareRequest(
      final HttpUrl url,
      final Map<String, String> headers,
      final Config config,
      final boolean agentless
  ) {
    return prepareRequest(url, headers, config, agentless, ContainerInfo.get());
  }

  static Request.Builder prepareRequest(
      final HttpUrl url,
      final Map<String, String> headers,
      final Config config,
      final boolean agentless,
      final ContainerInfo containerInfo
  ) {
    final boolean toAgent = !agentless && config.isAgentUrl(url.toString());
    Request.Builder builder = prepareRequest(url, headers, containerInfo, toAgent);

    final String apiKey = config.getApiKey();
    if (agentless && apiKey != null) {
      // we only add the api key header if we know we're doing agentless. No point in adding it to
      // other agent-based requests since we know the datadog-agent isn't going to make use of it.
      builder = builder.addHeader(DD_API_KEY, apiKey);
    }

    return builder;
  }

  static Request.Builder prepareRequest(
      final HttpUrl url,
      final Map<String, String> headers,
      final ContainerInfo containerInfo,
      final boolean toAgent
  ) {
    final Request.Builder builder = new Request.Builder()
      .url(url)
      .addHeader(DATADOG_META_LANG, "java")
      .addHeader(DATADOG_META_LANG_VERSION, JAVA_VERSION)
      .addHeader(DATADOG_META_LANG_INTERPRETER, JAVA_VM_NAME)
      .addHeader(DATADOG_META_LANG_INTERPRETER_VENDOR, JAVA_VM_VENDOR);

    if (toAgent) {
      addOriginHeaders(builder, containerInfo);
    }

    for (Map.Entry<String, String> e : headers.entrySet()) {
      builder.addHeader(e.getKey(), e.getValue());
    }

    return builder;
  }

  /**
   * Adds the origin detection headers ({@code Datadog-Container-ID}, {@code Datadog-Entity-ID} and
   * {@code Datadog-External-Env}) the Datadog Agent uses to resolve the container the request comes
   * from, using the values detected by {@link ContainerInfo}. Only the local Datadog Agent uses
   * them, so they must not be added to requests sent anywhere else.
   */
  public static Request.Builder addOriginHeaders(final Request.Builder builder) {
    return addOriginHeaders(builder, ContainerInfo.get());
  }

  /**
   * Adds the origin detection headers using the values detected by {@code containerInfo}. See
   * {@link #addOriginHeaders(Request.Builder)}.
   */
  public static Request.Builder addOriginHeaders(
      final Request.Builder builder,
      final ContainerInfo containerInfo
  ) {
    ContainerInfo.forEachOriginHeader(containerInfo, builder::addHeader);
    return builder;
  }

  /**
   * Returns the HTTP URL of the local Datadog Agent, or {@code null} if it cannot be parsed.
   */
  public static @Nullable HttpUrl parseAgentUrl(final Config config) {
    final String agentUrl = config.getAgentUrl();
    if (agentUrl == null) {
      return null;
    }
    // Relative endpoint resolution (e.g. resolve("info")) keeps a path prefix only when it ends
    // with a slash, so restore the trailing slash that toHttpUrl strips, if the configured URL
    // had one.
    final String httpUrl = toHttpUrl(agentUrl, config.getAgentHost(), config.getAgentPort());
    return HttpUrl.parse(
        agentUrl.endsWith("/") && !agentUrl.startsWith("unix:") ? httpUrl + "/" : httpUrl
    );
  }

  public static RequestBody msgpackRequestBodyOf(List<ByteBuffer> buffers) {
    return new ByteBufferRequestBody(buffers);
  }

  public static RequestBody gzippedMsgpackRequestBodyOf(List<ByteBuffer> buffers) {
    return new GZipByteBufferRequestBody(buffers);
  }

  public static RequestBody gzippedRequestBodyOf(RequestBody delegate) {
    return new GZipRequestBodyDecorator(delegate);
  }

  public static RequestBody jsonRequestBodyOf(byte[] json) {
    return new JsonRequestBody(json);
  }

  private static class JsonRequestBody extends RequestBody {
    private static final MediaType JSON = MediaType.get("application/json");
    private final byte[] json;

    private JsonRequestBody(byte[] json) {
      this.json = json;
    }

    @Override
    public long contentLength() {
      return json.length;
    }

    @Override
    public MediaType contentType() {
      return JSON;
    }

    @Override
    public void writeTo(BufferedSink sink) throws IOException {
      sink.write(json);
    }
  }

  private static class ByteBufferRequestBody extends RequestBody {
    private static final MediaType MSGPACK = MediaType.get("application/msgpack");
    private final List<ByteBuffer> buffers;

    private ByteBufferRequestBody(List<ByteBuffer> buffers) {
      this.buffers = buffers;
    }

    @Override
    public long contentLength() {
      long length = 0;
      for (ByteBuffer buffer : buffers) {
        length += buffer.remaining();
      }
      return length;
    }

    @Override
    public MediaType contentType() {
      return MSGPACK;
    }

    @Override
    public void writeTo(BufferedSink sink) throws IOException {
      for (ByteBuffer buffer : buffers) {
        ByteBuffer duplicate = buffer.duplicate();
        while (duplicate.hasRemaining()) {
          sink.write(duplicate);
        }
      }
    }
  }

  private static final class GZipByteBufferRequestBody extends ByteBufferRequestBody {
    private GZipByteBufferRequestBody(List<ByteBuffer> buffers) {
      super(buffers);
    }

    @Override
    public long contentLength() {
      return -1;
    }

    @Override
    public void writeTo(BufferedSink sink) throws IOException {
      BufferedSink gzipSink = Okio.buffer(new GzipSink(sink));

      super.writeTo(gzipSink);

      gzipSink.close();
    }
  }

  private static final class GZipRequestBodyDecorator extends RequestBody {
    private final RequestBody delegate;

    private GZipRequestBodyDecorator(RequestBody delegate) {
      this.delegate = delegate;
    }

    @Nullable
    @Override
    public MediaType contentType() {
      return delegate.contentType();
    }

    @Override
    public long contentLength() {
      return -1;
    }

    @Override
    public void writeTo(BufferedSink sink) throws IOException {
      BufferedSink gzipSink = Okio.buffer(new GzipSink(sink));
      delegate.writeTo(gzipSink);
      gzipSink.close();
    }
  }

  public static Response sendWithRetries(
      OkHttpClient httpClient,
      HttpRetryPolicy.Factory retryPolicyFactory,
      Request request
  ) throws IOException {
    return sendWithRetries((Call.Factory) httpClient, retryPolicyFactory, request);
  }

  public static Response sendWithRetries(
      Call.Factory callFactory,
      HttpRetryPolicy.Factory retryPolicyFactory,
      Request request
  ) throws IOException {
    return sendWithRetries(callFactory, retryPolicyFactory, request, response -> response);
  }

  public static <T> T sendWithRetries(
      Call.Factory callFactory,
      HttpRetryPolicy.Factory retryPolicyFactory,
      Request request,
      ResponseMapper<T> responseMapper
  ) throws IOException {
    try (HttpRetryPolicy retryPolicy = retryPolicyFactory.create()) {
      while (true) {
        Response response = null;
        try {
          response = callFactory.newCall(request).execute();
          if (response.isSuccessful()) {
            return responseMapper.map(response);
          }
          if (!retryPolicy.shouldRetry(response)) {
            return responseMapper.map(response);
          } else {
            closeQuietly(response);
            response = null;
          }
        } catch (Exception ex) {
          if (response != null) {
            closeQuietly(response);
          }
          if (!retryPolicy.shouldRetry(ex)) {
            throw ex;
          }
        }
        // If we get here, there has been an error, and we still have retries left
        retryPolicy.backoff();
      }
    }
  }

  @FunctionalInterface
  public interface ResponseMapper<T> {
    T map(Response response) throws IOException;
  }

  private static void closeQuietly(Response response) {
    try {
      response.close();
    } catch (Exception e) {
      // ignore
    }
  }

  public static boolean isPlainHttp(final HttpUrl url) {
    return url != null && "http".equalsIgnoreCase(url.scheme());
  }
}
