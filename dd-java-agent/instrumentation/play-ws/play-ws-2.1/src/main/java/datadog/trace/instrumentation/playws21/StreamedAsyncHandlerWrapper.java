package datadog.trace.instrumentation.playws21;

import datadog.context.Context;
import org.reactivestreams.Publisher;
import play.shaded.ahc.org.asynchttpclient.handler.StreamedAsyncHandler;

public class StreamedAsyncHandlerWrapper extends AsyncHandlerWrapper
    implements StreamedAsyncHandler {
  private final StreamedAsyncHandler streamedDelegate;

  public StreamedAsyncHandlerWrapper(final StreamedAsyncHandler delegate, final Context context) {
    super(delegate, context);
    streamedDelegate = delegate;
  }

  @Override
  public State onStream(final Publisher publisher) {
    return streamedDelegate.onStream(publisher);
  }
}
