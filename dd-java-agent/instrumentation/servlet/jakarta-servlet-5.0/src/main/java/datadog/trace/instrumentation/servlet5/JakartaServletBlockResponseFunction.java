package datadog.trace.instrumentation.servlet5;

import datadog.appsec.api.blocking.BlockingContentType;
import datadog.trace.api.gateway.BlockResponseFunction;
import datadog.trace.api.internal.TraceSegment;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;

/** Commits AppSec blocking responses decided after request entry on the servlet response. */
public class JakartaServletBlockResponseFunction implements BlockResponseFunction {
  private final HttpServletRequest request;
  private final HttpServletResponse response;

  public JakartaServletBlockResponseFunction(
      HttpServletRequest request, HttpServletResponse response) {
    this.request = request;
    this.response = response;
  }

  @Override
  public boolean tryCommitBlockingResponse(
      TraceSegment segment,
      int statusCode,
      BlockingContentType templateType,
      Map<String, String> extraHeaders,
      String securityResponseId) {
    JakartaServletBlockingHelper.commitBlockingResponse(
        segment, request, response, statusCode, templateType, extraHeaders, securityResponseId);
    return true;
  }
}
