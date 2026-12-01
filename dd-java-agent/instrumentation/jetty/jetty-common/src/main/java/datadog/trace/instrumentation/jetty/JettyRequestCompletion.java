package datadog.trace.instrumentation.jetty;

import static datadog.trace.bootstrap.instrumentation.decorator.HttpServerDecorator.DD_CONTEXT_ATTRIBUTE;

import datadog.context.Context;
import org.eclipse.jetty.server.Request;

/** Coordinates span completion between channel abort and recycle. */
public final class JettyRequestCompletion {
  private static final String COMPLETION = "datadog.jetty.completion";

  private JettyRequestCompletion() {}

  public static void recordFailure(Request request, Throwable failure) {
    if (request.getAttribute(DD_CONTEXT_ATTRIBUTE) instanceof Context
        && !Boolean.TRUE.equals(request.getAttribute(COMPLETION))) {
      // Write directly to Jetty's attributes to avoid invoking application listeners.
      request.getAttributes().setAttribute(COMPLETION, failure);
    }
  }

  /**
   * Claims the context for recycle or for an abort triggered by the recorded completion failure.
   * Recycle passes a null failure.
   */
  public static Context contextToFinish(Request request, Throwable failure) {
    Object context = request.getAttribute(DD_CONTEXT_ATTRIBUTE);
    if (!(context instanceof Context)) {
      return null;
    }

    Object completion = request.getAttribute(COMPLETION);
    if (Boolean.TRUE.equals(completion) || (failure != null && completion != failure)) {
      return null;
    }
    // Armeria may still recycle this channel after abort. Jetty clears the marker on recycle.
    request.getAttributes().setAttribute(COMPLETION, Boolean.TRUE);
    return (Context) context;
  }
}
