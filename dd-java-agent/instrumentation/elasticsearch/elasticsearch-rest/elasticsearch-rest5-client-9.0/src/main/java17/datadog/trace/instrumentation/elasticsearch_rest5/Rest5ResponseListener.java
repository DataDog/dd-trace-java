package datadog.trace.instrumentation.elasticsearch_rest5;

import static datadog.trace.instrumentation.elasticsearch_rest5.Rest5ClientDecorator.DECORATE;

import co.elastic.clients.transport.rest5_client.low_level.Response;
import co.elastic.clients.transport.rest5_client.low_level.ResponseListener;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;

/** Finishes the span of an asynchronous request when the response or failure is delivered. */
public final class Rest5ResponseListener implements ResponseListener {

  private final ResponseListener listener;
  private final AgentSpan span;

  public Rest5ResponseListener(final ResponseListener listener, final AgentSpan span) {
    this.listener = listener;
    this.span = span;
  }

  @Override
  public void onSuccess(final Response response) {
    DECORATE.onResponse(span, response);
    try {
      listener.onSuccess(response);
    } finally {
      DECORATE.beforeFinish(span);
      span.finish();
    }
  }

  @Override
  public void onFailure(final Exception e) {
    DECORATE.onError(span, e);
    try {
      listener.onFailure(e);
    } finally {
      DECORATE.beforeFinish(span);
      span.finish();
    }
  }
}
