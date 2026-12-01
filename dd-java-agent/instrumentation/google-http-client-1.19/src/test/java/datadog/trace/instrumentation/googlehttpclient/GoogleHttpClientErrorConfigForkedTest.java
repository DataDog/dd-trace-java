package datadog.trace.instrumentation.googlehttpclient;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.api.client.http.HttpRequest;
import com.google.api.client.http.HttpResponse;
import com.google.api.client.http.HttpResponseException;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Checks that the configured client error statuses and response header tags apply to the Google
 * HTTP client span in the same way whether {@code HttpRequest.execute()} throws {@link
 * HttpResponseException} or returns the response.
 */
@WithConfig(key = "trace.http.client.error.statuses", value = "500-599")
@WithConfig(key = "trace.response_header.tags", value = "x-request-id:test.request_id")
class GoogleHttpClientErrorConfigForkedTest extends AbstractGoogleHttpClientErrorTest {

  @ParameterizedTest
  @CsvSource({"404, true", "503, true", "404, false", "503, false"})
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
        () -> assertEquals(REQUEST_ID, span.getTag("test.request_id"), "response header tag"));
  }
}
