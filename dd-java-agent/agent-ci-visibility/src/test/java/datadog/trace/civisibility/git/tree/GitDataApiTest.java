package datadog.trace.civisibility.git.tree;

import static datadog.trace.agent.test.server.http.JavaTestHttpServer.httpServer;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertIterableEquals;
import static org.mockito.Mockito.mock;

import datadog.communication.BackendApi;
import datadog.communication.EvpProxyApi;
import datadog.communication.http.HttpRetryPolicy;
import datadog.communication.http.OkHttpUtils;
import datadog.trace.agent.test.server.http.JavaTestHttpServer;
import datadog.trace.agent.test.server.http.JavaTestHttpServer.HandlerApi;
import datadog.trace.api.civisibility.telemetry.CiVisibilityMetricCollector;
import datadog.trace.test.util.MultipartRequestParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import org.apache.commons.fileupload.FileItem;
import org.json.JSONException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.skyscreamer.jsonassert.JSONAssert;
import org.skyscreamer.jsonassert.JSONCompareMode;

class GitDataApiTest {

  private static final int REQUEST_TIMEOUT_MILLIS = 15_000;

  private static final String REPOSITORY_URL = "gitRemoteUrl";

  private static final String PACK_FILE_CONTENTS = "pack file contents";

  private static JavaTestHttpServer intakeServer;

  @TempDir Path tempDir;

  @BeforeAll
  static void startIntakeServer() {
    intakeServer =
        httpServer(server ->
            server.handlers(handlers -> {
              handlers.prefix(
                  "/api/v2/git/repository/search_commits", GitDataApiTest::handleSearchCommits);
              handlers.prefix("/api/v2/git/repository/packfile", GitDataApiTest::handlePackFile);
            }));
  }

  @AfterAll
  static void stopIntakeServer() {
    intakeServer.close();
  }

  @Test
  void testCommitsSearch() throws Exception {
    // given
    CiVisibilityMetricCollector metricCollector = mock(CiVisibilityMetricCollector.class);
    BackendApi evpProxy = givenEvpProxy();

    // when
    GitDataApi gitDataApi = new GitDataApi(evpProxy, metricCollector);
    Collection<String> commits = gitDataApi.searchCommits(REPOSITORY_URL, asList("sha1", "sha2"));

    // then
    assertIterableEquals(singletonList("sha2"), commits);
  }

  @Test
  void testPackFileUpload() throws Exception {
    // given
    CiVisibilityMetricCollector metricCollector = mock(CiVisibilityMetricCollector.class);
    BackendApi evpProxy = givenEvpProxy();
    Path packFile = givenPackFile();

    // when
    GitDataApi gitDataApi = new GitDataApi(evpProxy, metricCollector);
    gitDataApi.uploadPackFile(REPOSITORY_URL, "sha1", packFile);

    // then
    // if mock server does not receive expected request, tested method will throw an exception
  }

  private static void handleSearchCommits(HandlerApi api) throws JSONException {
    String expectedRequest =
        "{\"meta\": {\"repository_url\": \"gitRemoteUrl\"},"
            + " \"data\": [{\"id\": \"sha1\", \"type\": \"commit\"},"
            + " {\"id\": \"sha2\", \"type\": \"commit\"}]}";
    try {
      JSONAssert.assertEquals(
          expectedRequest, new String(api.getRequest().getBody(), UTF_8), JSONCompareMode.STRICT);
    } catch (AssertionError error) {
      api.getResponse().status(400).send();
      return;
    }
    api.getResponse().status(200).send("{\"data\": [{ \"id\": \"sha2\", \"type\": \"commit\" }] }");
  }

  private static void handlePackFile(HandlerApi api) throws Exception {
    Map<String, List<FileItem>> parsed =
        MultipartRequestParser.parseRequest(
            api.getRequest().getBody(), api.getRequest().getHeader("Content-Type"));
    List<FileItem> pushedShas = parsed.get("pushedSha");
    List<FileItem> packFiles = parsed.get("packfile");
    String expectedPushedSha =
        "{\"meta\": {\"repository_url\": \"gitRemoteUrl\"},"
            + " \"data\": {\"id\": \"sha1\", \"type\": \"commit\"}}";
    try {
      assertEquals(1, pushedShas.size());
      assertEquals(1, packFiles.size());
      JSONAssert.assertEquals(
          expectedPushedSha, new String(pushedShas.get(0).get(), UTF_8), JSONCompareMode.STRICT);
      assertEquals(PACK_FILE_CONTENTS, new String(packFiles.get(0).get(), UTF_8));
    } catch (AssertionError error) {
      api.getResponse().status(400).send();
      return;
    }
    api.getResponse().status(200).send();
  }

  private static BackendApi givenEvpProxy() {
    String traceId = "a-trace-id";
    HttpUrl proxyUrl = HttpUrl.get(intakeServer.getAddress());
    HttpRetryPolicy.Factory retryPolicyFactory = new HttpRetryPolicy.Factory(5, 100, 2.0);
    OkHttpClient client = OkHttpUtils.buildHttpClient(proxyUrl, REQUEST_TIMEOUT_MILLIS);
    return new EvpProxyApi(traceId, proxyUrl, "api", retryPolicyFactory, client, true);
  }

  private Path givenPackFile() throws IOException {
    Path packFile = tempDir.resolve("packFile");
    Files.write(packFile, PACK_FILE_CONTENTS.getBytes(UTF_8));
    return packFile;
  }
}
