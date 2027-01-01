import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Starts a child span and returns without finishing it, leaving the trace with a pending reference
 * when the handler exits. This mirrors a handler that hands work to an executor task that outlives
 * the invocation. The test finishes {@link #pending} afterwards.
 */
public class HandlerStreamingWithPendingChild implements RequestStreamHandler {
  public static final AtomicReference<AgentSpan> pending = new AtomicReference<>();

  @Override
  public void handleRequest(InputStream input, OutputStream output, Context context)
      throws IOException {
    pending.set(AgentTracer.startSpan("test", "handler.async-work"));
    output.write("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }
}
