package datadog.trace.instrumentation.playws21;

import datadog.context.Context;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import org.reactivestreams.Publisher;
import play.shaded.ahc.org.asynchttpclient.handler.StreamedAsyncHandler;

public class StreamedAsyncHandlerWrapper extends AsyncHandlerWrapper
    implements StreamedAsyncHandler {
  private final StreamedAsyncHandler streamedDelegate;

  public StreamedAsyncHandlerWrapper(
      final StreamedAsyncHandler delegate, final AgentSpan span, final Context context) {
    super(delegate, span, context);
    streamedDelegate = delegate;
  }

  @Override
  public State onStream(final Publisher publisher) {
    return streamedDelegate.onStream(publisher);
  }
}
