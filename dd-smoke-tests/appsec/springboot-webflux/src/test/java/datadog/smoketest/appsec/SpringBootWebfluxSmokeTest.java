package datadog.smoketest.appsec;

import static datadog.smoketest.appsec.AppSecRules.DEFAULT_APPSEC_PROPERTIES;
import static datadog.smoketest.appsec.AppSecRules.writeMergedRules;
import static datadog.smoketest.backend.AgentBackend.testAgent;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.squareup.moshi.JsonAdapter;
import com.squareup.moshi.Moshi;
import com.squareup.moshi.Types;
import datadog.smoketest.SmokeServerApp;
import datadog.trace.test.agent.decoder.DecodedSpan;
import datadog.trace.test.agent.decoder.DecodedTrace;
import datadog.trace.test.agent.decoder.Decoder;
import datadog.trace.test.util.PollingConditions;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * AppSec smoke test for Spring WebFlux on reactor-netty (Spring Boot 4), covering request and
 * response blocking. WebFlux request bodies are not inspected yet (APPSEC-72352), so there is no
 * body scenario.
 */
class SpringBootWebfluxSmokeTest {
  private static final String BUILD_DIR =
      new File(System.getProperty("datadog.smoketest.builddir")).getAbsolutePath();

  /** Default ruleset with the test rules appended, written before the app is launched. */
  private static final String RULES_PATH =
      writeMergedRules(
          System.getProperty("datadog.smoketest.agent.shadowJar.path"),
          "appsec_custom_rules.json",
          new File(BUILD_DIR, "appsec_custom_rules.json"));

  @RegisterExtension
  static final SmokeServerApp app =
      SmokeServerApp.named("springboot-webflux")
          .jar(System.getProperty("datadog.smoketest.webflux.uberJar.path"))
          .jvmArgs(DEFAULT_APPSEC_PROPERTIES)
          .jvmArgs("-Ddd.appsec.rules=" + RULES_PATH)
          // No static resource mapping, so an unmapped path gets the DispatcherHandler 404
          .args("--server.port=${app.httpPort}", "--spring.web.resources.add-mappings=false")
          .workingDirectory(new File(BUILD_DIR))
          .backend(testAgent())
          .build();

  private static final JsonAdapter<Map<String, Object>> APPSEC_JSON =
      new Moshi.Builder()
          .build()
          .adapter(Types.newParameterizedType(Map.class, String.class, Object.class));

  private static final OkHttpClient CLIENT = new OkHttpClient();

  @Test
  void requestWithNoAttackIsNotBlocked() {
    HttpResult response = execute(get("/hello"));

    assertEquals(200, response.code);
    assertEquals("OK", response.body);
    DecodedSpan rootSpan = rootSpanFor("/hello");
    assertNull(rootSpan.getMeta().get("appsec.blocked"));
    assertNull(rootSpan.getMeta().get("_dd.appsec.json"));
    assertEquals("200", rootSpan.getMeta().get("http.status_code"));
  }

  @Test
  void responseWithNonMatchingStatusIsNotBlocked() {
    HttpResult response = execute(get("/status?code=201"));

    assertEquals(201, response.code);
    assertEquals("status 201", response.body);
    DecodedSpan rootSpan = rootSpanFor("/status?code=201");
    assertNull(rootSpan.getMeta().get("appsec.blocked"));
    assertEquals("201", rootSpan.getMeta().get("http.status_code"));
  }

  @Test
  void attackIsDetectedInMonitoringMode() {
    HttpResult response =
        execute(request("/hello?scenario=scanner").addHeader("User-Agent", "Arachni/v1").build());

    assertEquals(200, response.code);
    assertEquals("OK", response.body);
    DecodedSpan rootSpan = rootSpanFor("/hello?scenario=scanner");
    Map<String, String> meta = rootSpan.getMeta();
    assertNull(meta.get("appsec.blocked"));
    assertEquals("200", meta.get("http.status_code"));
    assertEquals("/hello", meta.get("http.route"));
    String appsecJson = meta.get("_dd.appsec.json");
    assertNotNull(appsecJson, "_dd.appsec.json is not set");
    assertTrue(
        triggeredRuleIds(appsecJson).contains("ua0-600-12x"), "trigger ua0-600-12x not found");
  }

  @Test
  void blockRequestBasedOnQuery() {
    HttpResult response = execute(get("/hello?q=dd-test-query-block"));

    assertJsonBlockingPage(response);
    DecodedSpan rootSpan = assertBlockedSpan("/hello?q=dd-test-query-block", "__test_query_block");
    // The request is blocked before it reaches Spring, so no handler sets the route
    assertNull(rootSpan.getMeta().get("http.route"));
  }

  @Test
  void blockRequestBasedOnQueryWithHtmlResponse() {
    HttpResult response =
        execute(
            request("/hello?q=dd-test-query-block&accept=html")
                .addHeader("Accept", "text/html")
                .build());

    assertEquals(403, response.code);
    assertNotNull(response.contentType, "Content-Type is not set");
    assertTrue(
        response.contentType.startsWith("text/html"),
        "unexpected Content-Type " + response.contentType);
    assertTrue(response.body.contains("<title>You've been blocked</title>"), response.body);
    DecodedSpan rootSpan =
        assertBlockedSpan("/hello?q=dd-test-query-block&accept=html", "__test_query_block");
    assertNull(rootSpan.getMeta().get("http.route"));
  }

  @Test
  void blockOn404Response() {
    // No handler maps /nfd-probe/** (static resources are off): DispatcherHandler answers 404
    HttpResult response = execute(get("/nfd-probe/x"));

    assertJsonBlockingPage(response);
    assertBlockedSpan("/nfd-probe/x", "__test_nfd_probe_block");
  }

  @Test
  void blockOnControllerStatusResponse() {
    HttpResult response = execute(get("/status?code=418"));

    assertJsonBlockingPage(response);
    // The block replaces the controller response: its body never reaches the client
    assertFalse(response.body.contains("status 418"), response.body);
    DecodedSpan rootSpan = assertBlockedSpan("/status?code=418", "__test_status_418_block");
    // The response is blocked after Spring ran, so the route is set
    assertEquals("/status", rootSpan.getMeta().get("http.route"));
  }

  private static Request.Builder request(String pathAndQuery) {
    return new Request.Builder().url(app.url() + pathAndQuery).get();
  }

  private static Request get(String pathAndQuery) {
    return request(pathAndQuery).build();
  }

  private HttpResult execute(Request request) {
    try (Response response = CLIENT.newCall(request).execute()) {
      ResponseBody body = response.body();
      return new HttpResult(
          response.code(), response.header("Content-Type"), body == null ? "" : body.string());
    } catch (IOException e) {
      throw new UncheckedIOException(request.method() + " " + request.url() + " failed", e);
    }
  }

  /**
   * Waits for the root span of the request to {@code pathAndQuery}. Selecting by URL instead of
   * counting traces avoids picking up a late trace from the previous test.
   */
  private static DecodedSpan rootSpanFor(String pathAndQuery) {
    List<DecodedSpan> found = new ArrayList<>();
    new PollingConditions(30)
        .eventually(() -> {
          List<DecodedSpan> matching = new ArrayList<>();
          for (DecodedTrace trace : app.traces().getTraces()) {
            // The AppSec report is on the root span
            DecodedSpan root = Decoder.sortByStart(trace.getSpans()).get(0);
            if (pathAndQuery.equals(pathAndQuery(root.getMeta().get("http.url")))) {
              matching.add(root);
            }
          }
          assertEquals(1, matching.size(), "expected one root span for " + pathAndQuery);
          found.clear();
          found.add(matching.get(0));
        });
    return found.get(0);
  }

  private static String pathAndQuery(String url) {
    if (url == null) {
      return null;
    }
    URI uri = URI.create(url);
    return uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()
        ? uri.getRawPath() + "?" + uri.getRawQuery()
        : uri.getRawPath();
  }

  /** Asserts the client got the default JSON blocking page. */
  private static void assertJsonBlockingPage(HttpResult response) {
    assertEquals(403, response.code);
    assertNotNull(response.contentType, "Content-Type is not set");
    assertTrue(
        response.contentType.startsWith("application/json"),
        "unexpected Content-Type " + response.contentType);
    assertTrue(response.body.contains("\"title\":\"You've been blocked\""), response.body);
    assertTrue(response.body.contains("\"security_response_id\":"), response.body);
  }

  /** Asserts the root span of the request records the block by {@code ruleId}. */
  private static DecodedSpan assertBlockedSpan(String pathAndQuery, String ruleId) {
    DecodedSpan rootSpan = rootSpanFor(pathAndQuery);
    Map<String, String> meta = rootSpan.getMeta();
    assertEquals("true", meta.get("appsec.blocked"), "appsec.blocked is not set");
    assertEquals("403", meta.get("http.status_code"));
    String appsecJson = meta.get("_dd.appsec.json");
    assertNotNull(appsecJson, "_dd.appsec.json is not set");
    assertTrue(triggeredRuleIds(appsecJson).contains(ruleId), "trigger " + ruleId + " not found");
    return rootSpan;
  }

  @SuppressWarnings("unchecked")
  private static List<Object> triggeredRuleIds(String appsecJson) {
    Map<String, Object> report;
    try {
      report = APPSEC_JSON.fromJson(appsecJson);
    } catch (IOException e) {
      throw new UncheckedIOException("Invalid _dd.appsec.json: " + appsecJson, e);
    }
    Object triggers = report == null ? null : report.get("triggers");
    if (!(triggers instanceof List)) {
      return Collections.emptyList();
    }
    List<Object> ruleIds = new ArrayList<>();
    for (Map<String, Object> trigger : (List<Map<String, Object>>) triggers) {
      Map<String, Object> rule = (Map<String, Object>) trigger.get("rule");
      if (rule != null) {
        ruleIds.add(rule.get("id"));
      }
    }
    return ruleIds;
  }

  /** Status, content type and body of a fully read response. */
  private static final class HttpResult {
    final int code;
    final String contentType;
    final String body;

    HttpResult(int code, String contentType, String body) {
      this.code = code;
      this.contentType = contentType;
      this.body = body;
    }
  }
}
