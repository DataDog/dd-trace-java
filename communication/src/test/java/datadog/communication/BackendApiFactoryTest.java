package datadog.communication;

import static datadog.communication.EvpProxy.JAVA_TRACING_LIBRARY;
import static datadog.communication.EvpProxy.ORIGIN_HEADER;
import static datadog.communication.EvpProxy.ORIGIN_VERSION_HEADER;
import static datadog.communication.ddagent.DDAgentFeaturesDiscovery.V2_EVP_PROXY_ENDPOINT;
import static datadog.communication.ddagent.DDAgentFeaturesDiscovery.V4_EVP_PROXY_ENDPOINT;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_AGENTLESS_URL;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.communication.ddagent.DDAgentFeaturesDiscovery;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.communication.http.HttpRetryPolicy;
import datadog.metrics.api.Monitoring;
import datadog.trace.api.Config;
import datadog.trace.api.ProtocolVersion;
import datadog.trace.api.intake.Intake;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class BackendApiFactoryTest {

  private static final MediaType JSON = MediaType.parse("application/json");

  @ParameterizedTest
  @ValueSource(strings = {"datadoghq.com", "custom.example", "DATADOGHQ.EU", "mock-intake.invalid"})
  void eventPlatformDirectIntakeUsesExactHttpsHost(String site) {
    assertEventPlatformIntakeUrl(site);
  }

  @ParameterizedTest
  @MethodSource("boundaryValidSites")
  void eventPlatformDirectIntakeAcceptsDnsLengthBoundaries(String site) {
    assertEventPlatformIntakeUrl(site);
  }

  private static void assertEventPlatformIntakeUrl(final String site) {
    final HttpUrl url = BackendApiFactory.buildEventPlatformIntakeUrl(site);

    assertEquals("https", url.scheme());
    assertEquals("event-platform-intake." + site.toLowerCase(Locale.ROOT), url.host());
    assertEquals(443, url.port());
    assertEquals("/api/v2/", url.encodedPath());
    assertEquals("", url.username());
    assertEquals("", url.password());
    assertNull(url.encodedQuery());
    assertNull(url.encodedFragment());
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(
      strings = {
        "datadoghq.com@evil.example",
        "datadoghq.com:password@evil.example",
        "https://datadoghq.com",
        "datadoghq.com:443",
        "datadoghq.com:8443",
        "datadoghq.com/path",
        "datadoghq.com?query=value",
        "datadoghq.com#fragment",
        "dätadoghq.com",
        "data doghq.com",
        " datadoghq.com",
        "datadoghq.com ",
        "datadoghq.com\\evil.example",
        "-foo.bar",
        "foo-.bar",
        "foo.-bar",
        "foo.bar-",
        "foo_bar.com",
        ".foo.bar",
        "foo..bar",
        "foo.bar."
      })
  void eventPlatformDirectIntakeRejectsUnsafeSite(String site) {
    assertThrows(
        IllegalArgumentException.class, () -> BackendApiFactory.buildEventPlatformIntakeUrl(site));
  }

  @ParameterizedTest
  @MethodSource("invalidLengthSites")
  void eventPlatformDirectIntakeRejectsDnsLengthOverflow(String site) {
    assertThrows(
        IllegalArgumentException.class, () -> BackendApiFactory.buildEventPlatformIntakeUrl(site));
  }

  private static Stream<String> boundaryValidSites() {
    return Stream.of(
        repeatedAsciiLabel(63) + ".invalid",
        repeatedAsciiLabel(63)
            + "."
            + repeatedAsciiLabel(63)
            + "."
            + repeatedAsciiLabel(63)
            + "."
            + repeatedAsciiLabel(39));
  }

  private static Stream<String> invalidLengthSites() {
    return Stream.of(
        repeatedAsciiLabel(64) + ".invalid",
        repeatedAsciiLabel(63)
            + "."
            + repeatedAsciiLabel(63)
            + "."
            + repeatedAsciiLabel(63)
            + "."
            + repeatedAsciiLabel(40));
  }

  private static String repeatedAsciiLabel(final int length) {
    final char[] label = new char[length];
    Arrays.fill(label, 'a');
    return new String(label);
  }

  @ParameterizedTest
  @ValueSource(ints = {301, 302, 307, 308})
  void featureFlagDirectIntakeDoesNotFollowRedirects(final int statusCode) throws Exception {
    final MockWebServer intake = new MockWebServer();
    final MockWebServer redirectTarget = new MockWebServer();
    final OkHttpClient sharedClient = new OkHttpClient.Builder().build();
    final OkHttpClient directClient = BackendApiFactory.directIntakeHttpClient(sharedClient, false);
    redirectTarget.start();
    intake.enqueue(
        new MockResponse()
            .setResponseCode(statusCode)
            .setHeader("Location", redirectTarget.url("/redirected")));
    intake.start();
    try {
      final IntakeApi api =
          new IntakeApi(
              intake.url("/api/v2/"),
              "api-key",
              "123",
              HttpRetryPolicy.Factory.NEVER_RETRY,
              directClient,
              false);

      assertThrows(
          IOException.class,
          () ->
              api.post(
                  "flagevaluation",
                  RequestBody.create(JSON, "{}".getBytes(StandardCharsets.UTF_8)),
                  stream -> null,
                  null,
                  false));

      final RecordedRequest request = intake.takeRequest();
      assertEquals("api-key", request.getHeader("DD-API-KEY"));
      assertEquals(1, intake.getRequestCount());
      assertEquals(0, redirectTarget.getRequestCount());
    } finally {
      directClient.dispatcher().executorService().shutdownNow();
      directClient.connectionPool().evictAll();
      sharedClient.dispatcher().executorService().shutdownNow();
      sharedClient.connectionPool().evictAll();
      intake.shutdown();
      redirectTarget.shutdown();
    }
  }

  @Test
  void noBackendApiWhenAgentDoesNotAdvertiseEvpProxy() {
    final FakeFeaturesDiscovery discovery = new FakeFeaturesDiscovery(null);
    final BackendApiFactory factory =
        new BackendApiFactory(Config.get(), sharedCommunicationObjects(discovery, null));

    assertNull(factory.createBackendApi(Intake.EVENT_PLATFORM, false));
  }

  @Test
  void advertisedEvpProxyEndpointSupportsDisabledResponseCompression() throws Exception {
    final MockWebServer agent = new MockWebServer();
    agent.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
    agent.start();
    try {
      final FakeFeaturesDiscovery discovery = new FakeFeaturesDiscovery(V4_EVP_PROXY_ENDPOINT);
      final BackendApiFactory factory =
          new BackendApiFactory(
              Config.get(), sharedCommunicationObjects(discovery, agent.url("/")));
      final BackendApi api = factory.createBackendApi(Intake.EVENT_PLATFORM, false);

      assertNotNull(api);
      api.post(
          "flagevaluation",
          RequestBody.create(JSON, "{}".getBytes(StandardCharsets.UTF_8)),
          stream -> null,
          null,
          false);

      final RecordedRequest request = agent.takeRequest();
      assertEquals("/evp_proxy/v4/api/v2/flagevaluation", request.getPath());
    } finally {
      agent.shutdown();
    }
  }

  @Test
  void evpProxyKeepsHistoricalRelativeUrlResolution() throws Exception {
    final MockWebServer agent = new MockWebServer();
    agent.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
    agent.start();
    try {
      final FakeFeaturesDiscovery discovery = new FakeFeaturesDiscovery(V4_EVP_PROXY_ENDPOINT);
      final BackendApiFactory factory =
          new BackendApiFactory(
              Config.get(), sharedCommunicationObjects(discovery, agent.url("/agent/base")));
      final BackendApi api = factory.createBackendApi(Intake.EVENT_PLATFORM, false);

      assertNotNull(api);
      api.post(
          "flagevaluation",
          RequestBody.create(JSON, "{}".getBytes(StandardCharsets.UTF_8)),
          stream -> null,
          null,
          false);

      assertEquals("/agent/evp_proxy/v4/api/v2/flagevaluation", agent.takeRequest().getPath());
    } finally {
      agent.shutdown();
    }
  }

  @Test
  void discoveryKeepsHistoricalUrlResolutionAndAcceptsCaseInsensitiveCapabilities()
      throws Exception {
    final MockWebServer agent = new MockWebServer();
    agent.enqueue(
        new MockResponse()
            .setResponseCode(200)
            .setBody(
                "{\"endpoints\":[\"v0.5/traces\",\"/evp_proxy/v4/\"],"
                    + "\"evp_proxy_allowed_headers\":[\"dd-evp-origin\","
                    + "\"DD-EVP-ORIGIN-VERSION\"]}"));
    agent.start();
    try {
      final DDAgentFeaturesDiscovery discovery =
          new DDAgentFeaturesDiscovery(
              new OkHttpClient(),
              Monitoring.DISABLED,
              agent.url("/agent/base"),
              ProtocolVersion.V0_5,
              true,
              false);

      discovery.discover();

      assertEquals("/agent/info", agent.takeRequest().getPath());
      assertEquals(V4_EVP_PROXY_ENDPOINT, discovery.getEvpProxyEndpoint());
      assertTrue(discovery.supportsEvpProxyHeaders(asList(ORIGIN_HEADER, ORIGIN_VERSION_HEADER)));
    } finally {
      agent.shutdown();
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{}",
        "{\"evp_proxy_allowed_headers\":null}",
        "{\"evp_proxy_allowed_headers\":[\"DD-EVP-ORIGIN\"]}",
        "{\"evp_proxy_allowed_headers\":[\"DD-EVP-ORIGIN-VERSION\"]}"
      })
  void discoveryRejectsMissingOrPartialIdentityCapabilities(final String capabilityJson)
      throws Exception {
    final MockWebServer agent = new MockWebServer();
    final String fields = capabilityJson.substring(1, capabilityJson.length() - 1);
    agent.enqueue(
        new MockResponse()
            .setResponseCode(200)
            .setBody(
                "{\"endpoints\":[\"v0.5/traces\",\"evp_proxy/v4/\"]"
                    + (fields.isEmpty() ? "" : "," + fields)
                    + "}"));
    agent.start();
    try {
      final DDAgentFeaturesDiscovery discovery =
          new DDAgentFeaturesDiscovery(
              new OkHttpClient(),
              Monitoring.DISABLED,
              agent.url("/"),
              ProtocolVersion.V0_5,
              true,
              false);

      discovery.discover();

      assertEquals(V4_EVP_PROXY_ENDPOINT, discovery.getEvpProxyEndpoint());
      assertFalse(discovery.supportsEvpProxyHeaders(asList(ORIGIN_HEADER, ORIGIN_VERSION_HEADER)));

      // The capability gate must not depend on whether the factory emits SDK identity headers.
      final BackendApiFactory factory =
          new BackendApiFactory(
              Config.get(), sharedCommunicationObjects(discovery, agent.url("/")), true);
      assertNull(
          factory.createEvpProxyApi(
              Intake.EVENT_PLATFORM,
              false,
              HttpRetryPolicy.Factory.NEVER_RETRY,
              false,
              asList(ORIGIN_HEADER, ORIGIN_VERSION_HEADER)));
    } finally {
      agent.shutdown();
    }
  }

  @Test
  void featureFlagProxyRequestCarriesSdkIdentityWithoutDirectCredentials() throws Exception {
    final MockWebServer agent = new MockWebServer();
    agent.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
    agent.start();
    try {
      final FakeFeaturesDiscovery discovery = new FakeFeaturesDiscovery(V4_EVP_PROXY_ENDPOINT);
      final BackendApiFactory factory =
          new BackendApiFactory(
              Config.get(),
              sharedCommunicationObjects(discovery, agent.url("/")),
              sdkHeaders(),
              true);
      final BackendApi api =
          factory.createEvpProxyApi(
              Intake.EVENT_PLATFORM,
              false,
              HttpRetryPolicy.Factory.NEVER_RETRY,
              false,
              asList(ORIGIN_HEADER, ORIGIN_VERSION_HEADER));

      assertNotNull(api);
      api.post(
          "exposures",
          RequestBody.create(JSON, "{}".getBytes(StandardCharsets.UTF_8)),
          stream -> null,
          null,
          false);

      final RecordedRequest request = agent.takeRequest();
      assertEquals("/evp_proxy/v4/api/v2/exposures", request.getPath());
      assertEquals("event-platform-intake", request.getHeader("X-Datadog-EVP-Subdomain"));
      assertEquals(JAVA_TRACING_LIBRARY, request.getHeader(ORIGIN_HEADER));
      assertEquals("test-version", request.getHeader(ORIGIN_VERSION_HEADER));
      assertNull(request.getHeader("DD-API-KEY"));
      assertEquals(1, agent.getRequestCount());
    } finally {
      agent.shutdown();
    }
  }

  @Test
  @WithConfig(key = "API_KEY", value = "api-key", env = true)
  void directIntakeSendsConfiguredRequestHeaders() throws Exception {
    final MockWebServer intake = new MockWebServer();
    intake.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
    intake.start();
    final SharedCommunicationObjects sco =
        sharedCommunicationObjects(new FakeFeaturesDiscovery(null), null);
    try {
      final Properties properties = new Properties();
      properties.setProperty(
          CIVISIBILITY_AGENTLESS_URL, intake.url("/").toString().replaceAll("/$", ""));
      final Config config = Config.get(properties);
      final BackendApiFactory factory =
          new BackendApiFactory(
              config, sco, singletonMap(ORIGIN_HEADER, JAVA_TRACING_LIBRARY), false);

      // followRedirects=false mirrors the feature-flagging caller, so this also covers the
      // interaction between the redirect-scoped client and the header interceptor.
      final BackendApi api = factory.createDirectIntakeApi(Intake.API, false, false);

      assertNotNull(api);
      api.post(
          "flagevaluation",
          RequestBody.create(JSON, "{}".getBytes(StandardCharsets.UTF_8)),
          stream -> null,
          null,
          false);

      final RecordedRequest request = intake.takeRequest();
      assertEquals(JAVA_TRACING_LIBRARY, request.getHeader(ORIGIN_HEADER));
      assertEquals("api-key", request.getHeader("DD-API-KEY"));
    } finally {
      sco.getIntakeHttpClient().connectionPool().evictAll();
      intake.shutdown();
    }
  }

  @Test
  void featureFlagDirectRequestCarriesCredentialsAndIdentityExactlyOnce() throws Exception {
    final MockWebServer intake = new MockWebServer();
    intake.enqueue(new MockResponse().setResponseCode(500).setBody("failed"));
    intake.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
    intake.start();
    final OkHttpClient sharedClient = new OkHttpClient.Builder().build();
    final BackendApiFactory factory =
        new BackendApiFactory(
            Config.get(),
            sharedCommunicationObjects(new FakeFeaturesDiscovery(null), null),
            sdkHeaders(),
            true);
    final OkHttpClient directClient = factory.configureHttpClient(sharedClient);
    try {
      final IntakeApi api =
          new IntakeApi(
              intake.url("/api/v2/"),
              "api-key",
              "123",
              HttpRetryPolicy.Factory.NEVER_RETRY,
              directClient,
              false);

      assertThrows(
          IOException.class,
          () ->
              api.post(
                  "flagevaluation",
                  RequestBody.create(JSON, "{}".getBytes(StandardCharsets.UTF_8)),
                  stream -> null,
                  null,
                  false));

      final RecordedRequest request = intake.takeRequest();
      assertEquals("/api/v2/flagevaluation", request.getPath());
      assertEquals("api-key", request.getHeader("DD-API-KEY"));
      assertEquals("dd-trace-java", request.getHeader("DD-EVP-ORIGIN"));
      assertEquals("test-version", request.getHeader("DD-EVP-ORIGIN-VERSION"));
      assertNull(request.getHeader("X-Datadog-EVP-Subdomain"));
      assertEquals(1, intake.getRequestCount());
      assertEquals(false, directClient.retryOnConnectionFailure());
    } finally {
      directClient.dispatcher().executorService().shutdownNow();
      directClient.connectionPool().evictAll();
      sharedClient.dispatcher().executorService().shutdownNow();
      sharedClient.connectionPool().evictAll();
      intake.shutdown();
    }
  }

  @Test
  void fixedV2CompatibilityRouteDoesNotDependOnDiscovery() throws Exception {
    final MockWebServer agent = new MockWebServer();
    agent.enqueue(new MockResponse().setResponseCode(500).setBody("ambiguous"));
    agent.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
    agent.start();
    try {
      final FakeFeaturesDiscovery discovery = new FakeFeaturesDiscovery(null);
      final BackendApiFactory factory =
          new BackendApiFactory(
              Config.get(), sharedCommunicationObjects(discovery, agent.url("/")));

      final BackendApi api =
          factory.createEvpProxyApiForEndpoint(
              Intake.EVENT_PLATFORM,
              false,
              HttpRetryPolicy.Factory.NEVER_RETRY,
              V2_EVP_PROXY_ENDPOINT);

      assertNotNull(api);
      assertThrows(
          HttpResponseException.class,
          () ->
              api.post(
                  "flagevaluation",
                  RequestBody.create(JSON, "{}".getBytes(StandardCharsets.UTF_8)),
                  stream -> null,
                  null,
                  false));
      api.post(
          "flagevaluation",
          RequestBody.create(JSON, "{}".getBytes(StandardCharsets.UTF_8)),
          stream -> null,
          null,
          false);
      assertEquals("/evp_proxy/v2/api/v2/flagevaluation", agent.takeRequest().getPath());
      assertEquals("/evp_proxy/v2/api/v2/flagevaluation", agent.takeRequest().getPath());
      assertEquals(2, agent.getRequestCount());
    } finally {
      agent.shutdown();
    }
  }

  @Test
  void capabilityGatedProxyRequiresHeadersWithoutRequestHeaderConfiguration() {
    final FakeFeaturesDiscovery discovery = new FakeFeaturesDiscovery(V4_EVP_PROXY_ENDPOINT, false);
    final BackendApiFactory factory =
        new BackendApiFactory(Config.get(), sharedCommunicationObjects(discovery, null), true);

    assertNull(
        factory.createEvpProxyApi(
            Intake.EVENT_PLATFORM,
            false,
            HttpRetryPolicy.Factory.NEVER_RETRY,
            false,
            asList(ORIGIN_HEADER, ORIGIN_VERSION_HEADER)));
  }

  @Test
  void recoveryRequestForcesFreshDiscovery() {
    final FakeFeaturesDiscovery discovery = new FakeFeaturesDiscovery(null);
    final BackendApiFactory factory =
        new BackendApiFactory(Config.get(), sharedCommunicationObjects(discovery, null));

    assertNull(
        factory.createEvpProxyApi(
            Intake.EVENT_PLATFORM,
            false,
            HttpRetryPolicy.Factory.NEVER_RETRY,
            true,
            asList(ORIGIN_HEADER, ORIGIN_VERSION_HEADER)));
    assertEquals(1, discovery.forcedDiscoveries);
    assertEquals(0, discovery.outdatedDiscoveries);
  }

  @Test
  void explicitNoRetryProxyPolicyDoesNotReplayAmbiguousFailure() throws Exception {
    final MockWebServer agent = new MockWebServer();
    agent.enqueue(new MockResponse().setResponseCode(500).setBody("ambiguous"));
    agent.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
    agent.start();
    try {
      final FakeFeaturesDiscovery discovery = new FakeFeaturesDiscovery(V4_EVP_PROXY_ENDPOINT);
      final BackendApiFactory factory =
          new BackendApiFactory(
              Config.get(), sharedCommunicationObjects(discovery, agent.url("/")));
      final BackendApi api =
          factory.createEvpProxyApi(
              Intake.EVENT_PLATFORM, false, HttpRetryPolicy.Factory.NEVER_RETRY);

      assertNotNull(api);
      assertThrows(
          HttpResponseException.class,
          () ->
              api.post(
                  "flagevaluation",
                  RequestBody.create(JSON, "{}".getBytes(StandardCharsets.UTF_8)),
                  stream -> null,
                  null,
                  false));

      assertEquals(1, agent.getRequestCount());
    } finally {
      agent.shutdown();
    }
  }

  private static SharedCommunicationObjects sharedCommunicationObjects(
      final DDAgentFeaturesDiscovery discovery, final HttpUrl agentUrl) {
    final TestSharedCommunicationObjects sco = new TestSharedCommunicationObjects(discovery);
    sco.agentUrl = agentUrl != null ? agentUrl : HttpUrl.get("http://localhost:8126/");
    sco.agentHttpClient = new OkHttpClient();
    return sco;
  }

  private static Map<String, String> sdkHeaders() {
    final Map<String, String> headers = new HashMap<>(2);
    headers.put("DD-EVP-ORIGIN", "dd-trace-java");
    headers.put("DD-EVP-ORIGIN-VERSION", "test-version");
    return headers;
  }

  private static final class TestSharedCommunicationObjects extends SharedCommunicationObjects {
    private final DDAgentFeaturesDiscovery discovery;

    private TestSharedCommunicationObjects(final DDAgentFeaturesDiscovery discovery) {
      this.discovery = discovery;
    }

    @Override
    public DDAgentFeaturesDiscovery featuresDiscovery(final Config config) {
      return discovery;
    }
  }

  private static final class FakeFeaturesDiscovery extends DDAgentFeaturesDiscovery {
    private final String evpProxyEndpoint;
    private final boolean supportsRequestHeaders;
    private int forcedDiscoveries;
    private int outdatedDiscoveries;

    private FakeFeaturesDiscovery(final String evpProxyEndpoint) {
      this(evpProxyEndpoint, true);
    }

    private FakeFeaturesDiscovery(
        final String evpProxyEndpoint, final boolean supportsRequestHeaders) {
      super(
          new OkHttpClient(),
          Monitoring.DISABLED,
          HttpUrl.get("http://localhost:8126/"),
          ProtocolVersion.V0_5,
          true,
          false);
      this.evpProxyEndpoint = evpProxyEndpoint;
      this.supportsRequestHeaders = supportsRequestHeaders;
    }

    @Override
    public void discover() {
      forcedDiscoveries++;
    }

    @Override
    public void discoverIfOutdated() {
      outdatedDiscoveries++;
    }

    @Override
    public String getEvpProxyEndpoint() {
      return evpProxyEndpoint;
    }

    @Override
    public boolean supportsEvpProxy() {
      return evpProxyEndpoint != null;
    }

    @Override
    public boolean supportsEvpProxyHeaders(final Iterable<String> requiredHeaders) {
      return supportsRequestHeaders;
    }
  }
}
