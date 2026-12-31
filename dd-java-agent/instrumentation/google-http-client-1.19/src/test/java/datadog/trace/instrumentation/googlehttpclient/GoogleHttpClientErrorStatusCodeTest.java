package datadog.trace.instrumentation.googlehttpclient;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.instrumentation.googlehttpclient.GoogleHttpClientDecorator.DECORATE;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import com.google.api.client.http.HttpHeaders;
import com.google.api.client.http.HttpRequest;
import com.google.api.client.http.HttpResponse;
import com.google.api.client.http.HttpResponseException;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.DDSpan;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;

/**
 * Checks how the Google HTTP client span is tagged when the server answers with a non-2xx status,
 * with the default configuration: only 4xx statuses are client errors. The span must be the same
 * whether {@code HttpRequest.execute()} throws {@link HttpResponseException}, which is the default
 * behavior ({@code throwExceptionOnExecuteError = true}), or returns the response.
 */
class GoogleHttpClientErrorStatusCodeTest extends AbstractGoogleHttpClientErrorTest {
  @TableTest({
    "scenario      | status                         | throwOnError",
    "4xx exception | {400, 401, 403, 404, 409, 429} | true        ",
    "5xx exception | {500, 502, 503, 504}           | true        ",
    "4xx response  | 404                            | false       ",
    "5xx response  | {500, 503}                     | false       "
  })
  void executeTagsStatusAndFollowsClientErrorStatuses(int status, boolean throwOnError)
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

    assertClientSpan(status, throwOnError);
  }

  @ParameterizedTest
  @ValueSource(ints = {404, 500})
  void executeAsyncTagsStatusAndFollowsClientErrorStatuses(int status) throws Exception {
    RESPONSE_STATUS.set(status);
    HttpRequest request = buildRequest(true);

    ExecutionException thrown =
        assertThrows(ExecutionException.class, () -> request.executeAsync().get());
    assertInstanceOf(HttpResponseException.class, thrown.getCause());
    assertEquals(status, ((HttpResponseException) thrown.getCause()).getStatusCode());

    assertClientSpan(status, true);
  }

  @Test
  void statusIsReadFromTheCauseOfAnExecutionException() {
    HttpResponseException cause =
        new HttpResponseException.Builder(500, "Server Error", new HttpHeaders()).build();
    AgentSpan span = startSpan("test", "test");
    try {
      DECORATE.onError(span, new ExecutionException(cause));
    } finally {
      span.finish();
    }

    assertEquals(500, ((DDSpan) span).getHttpStatusCode(), "http.status_code");
  }

  private static void assertClientSpan(int status, boolean thrown) throws Exception {
    boolean clientError = status >= 400 && status < 500;
    DDSpan span = clientSpan();
    assertAll(
        () -> assertEquals("GET /error", span.getResourceName().toString()),
        () -> assertEquals(status, span.getHttpStatusCode(), "http.status_code"),
        () -> assertEquals(clientError, span.isError(), "error"),
          () -> {
            if (clientError && thrown) {
              assertEquals(
                  HttpResponseException.class.getName(),
                  String.valueOf(span.getTag("error.type")),
                  "error.type"
              );
            } else {
              assertNull(span.getTag("error.type"), "error.type");
            }
          },
        () -> assertFalse(span.getTags().containsKey("test.request_id"), "response header tag")
    );
  }
}
