package datadog.trace.instrumentation.googlehttpclient;

import static datadog.trace.api.DDTags.ERROR_TYPE;
import static datadog.trace.api.config.GeneralConfig.TRACE_OTEL_SEMANTICS_ENABLED;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.api.client.http.HttpRequest;
import com.google.api.client.http.HttpResponse;
import com.google.api.client.http.HttpResponseException;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import org.tabletest.junit.TableTest;

/**
 * Checks that client error statuses, OpenTelemetry error types, and response header tags work the
 * same way whether {@code HttpRequest.execute()} throws {@link HttpResponseException} or returns
 * the response.
 */
@WithConfig(key = TRACE_OTEL_SEMANTICS_ENABLED, value = "true")
@WithConfig(key = "trace.http.client.error.statuses", value = "500-599")
@WithConfig(key = "trace.response_header.tags", value = "x-request-id:test.request_id")
class GoogleHttpClientErrorConfigForkedTest extends AbstractGoogleHttpClientErrorTest {

  @TableTest({
    "scenario                                 | status | throwOnError",
    "exception outside configured error range | 404    | true        ",
    "exception inside configured error range  | 503    | true        ",
    "response outside configured error range  | 404    | false       ",
    "response inside configured error range   | 503    | false       "
  })
  void executeFollowsConfiguredErrorStatusesAndHeaderTags(int status, boolean throwOnError)
      throws Exception {
    RESPONSE_STATUS.set(status);
    HttpRequest request = buildRequest(throwOnError);

    if (throwOnError) {
      HttpResponseException thrown = assertThrows(HttpResponseException.class, request::execute);
      assertEquals(status, thrown.getStatusCode());
    } else {
      HttpResponse response = request.execute();
      assertEquals(status, response.getStatusCode());
      response.disconnect();
    }

    DDSpan span = clientSpan();
    assertAll(
        () -> assertEquals(status, span.getHttpStatusCode(), "http.status_code"),
        () -> assertEquals(status >= 500, span.isError(), "error"),
        () ->
            assertEquals(
                status >= 500 ? Integer.toString(status) : null,
                span.getTag(ERROR_TYPE),
                ERROR_TYPE),
        () -> assertEquals(REQUEST_ID, span.getTag("test.request_id"), "response header tag"));
  }
}
