package datadog.trace.instrumentation.weblogic;

import datadog.appsec.api.blocking.BlockingContentType;
import datadog.trace.api.gateway.BlockResponseFunction;
import datadog.trace.api.internal.TraceSegment;
import datadog.trace.instrumentation.servlet5.JakartaServletBlockingHelper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;

/** Commits AppSec blocking responses decided after request entry on the servlet response. */
public class JakartaServletBlockResponseFunction implements BlockResponseFunction {
  private final HttpServletRequest request;
  private final HttpServletResponse response;
  private volatile boolean blockingResponseInitiated;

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
    // A later blocking evaluation finds the response committed by an earlier successful block;
    // report it as handled rather than as a block failure, as TomcatBlockResponseFunction does.
    if (blockingResponseInitiated) {
      return true;
    }
    boolean committed =
        JakartaServletBlockingHelper.commitBlockingResponse(
            segment, request, response, statusCode, templateType, extraHeaders, securityResponseId);
    if (committed) {
      blockingResponseInitiated = true;
    }
    return committed;
  }
}
