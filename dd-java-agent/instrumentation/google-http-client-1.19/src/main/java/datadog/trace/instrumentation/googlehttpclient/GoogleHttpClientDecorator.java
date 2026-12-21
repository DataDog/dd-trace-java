package datadog.trace.instrumentation.googlehttpclient;

import static datadog.trace.api.DDTags.ERROR_TYPE;

import com.google.api.client.http.HttpHeaders;
import com.google.api.client.http.HttpRequest;
import com.google.api.client.http.HttpResponse;
import com.google.api.client.http.HttpResponseException;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.URIUtils;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.HttpClientDecorator;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.concurrent.ExecutionException;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

public class GoogleHttpClientDecorator extends HttpClientDecorator<HttpRequest, HttpResponse> {
  private static final Pattern URL_REPLACEMENT = Pattern.compile("%20");
  public static final CharSequence GOOGLE_HTTP_CLIENT =
      UTF8BytesString.create("google-http-client");
  private static final BiFunction<HttpHeaders, String, String> EXCEPTION_HEADER_GETTER =
      HttpHeaders::getFirstHeaderStringValue;
  public static final GoogleHttpClientDecorator DECORATE = new GoogleHttpClientDecorator();
  public static final CharSequence HTTP_REQUEST = UTF8BytesString.create(DECORATE.operationName());

  @Override
  protected String method(final HttpRequest httpRequest) {
    return httpRequest.getRequestMethod();
  }

  @Override
  protected URI url(final HttpRequest httpRequest) throws URISyntaxException {
    // Google uses %20 (space) instead of "+" for spaces in the fragment
    // Add "+" back for consistency with the other http client instrumentations
    final String url = httpRequest.getUrl().build();
    final String fixedUrl = URL_REPLACEMENT.matcher(url).replaceAll("+");
    return URIUtils.safeParse(fixedUrl);
  }

  public void prepareSpan(AgentSpan span, HttpRequest request) {
    DECORATE.afterStart(span);
    DECORATE.onRequest(span, request);
  }

  @Override
  protected int status(final HttpResponse httpResponse) {
    return httpResponse.getStatusCode();
  }

  /**
   * When {@code execute()} throws {@link HttpResponseException} for a non-2xx status there is no
   * response to decorate the span from, so the status and the headers carried by the exception go
   * through the same handling as a response. The span is then an error only when the status is a
   * configured client error status, as it is when {@code throwExceptionOnExecuteError} is disabled.
   */
  @Override
  protected void doOnError(final AgentSpan span, final Throwable throwable, byte errorPriority) {
    final Throwable error =
        throwable instanceof ExecutionException ? throwable.getCause() : throwable;
    if (error instanceof HttpResponseException) {
      final HttpResponseException responseException = (HttpResponseException) error;
      final int status = responseException.getStatusCode();
      if (status > 0) {
        final boolean errorStatus = onResponseStatus(span, status);
        onResponseHeaders(span, responseException.getHeaders(), EXCEPTION_HEADER_GETTER);
        if (errorStatus) {
          final Object errorType = OTEL_SEMANTICS ? span.getTag(ERROR_TYPE) : null;
          super.doOnError(span, throwable, errorPriority);
          if (OTEL_SEMANTICS) {
            // Restore the response error type after recording the exception details.
            span.setTag(ERROR_TYPE, errorType);
          }
        }
        // Falling through would record the exception twice for configured error statuses
        // and mark the span as an error for other statuses.
        return;
      }
    }
    super.doOnError(span, throwable, errorPriority);
  }

  @Override
  protected String[] instrumentationNames() {
    return new String[] {"google-http-client"};
  }

  @Override
  protected CharSequence component() {
    return GOOGLE_HTTP_CLIENT;
  }

  @Override
  protected String getRequestHeader(HttpRequest request, String headerName) {
    return request.getHeaders().getFirstHeaderStringValue(headerName);
  }

  @Override
  protected String getResponseHeader(HttpResponse response, String headerName) {
    return response.getHeaders().getFirstHeaderStringValue(headerName);
  }
}
