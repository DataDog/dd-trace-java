package datadog.trace.instrumentation.synapse3;

import static java.util.concurrent.TimeUnit.SECONDS;

import org.apache.axis2.context.MessageContext;
import org.apache.http.HttpRequest;
import org.apache.http.HttpResponse;
import org.apache.http.nio.NHttpServerConnection;
import org.apache.synapse.transport.passthru.api.PassThroughNHttpGetProcessor;

/**
 * Serves GET requests like the stock processor. For a request whose query names {@link
 * #WORKER_EXITS_LATE}, it then holds the server worker until the I/O reactor has written the whole
 * response, which is what happens when the worker thread is descheduled right after it hands the
 * response over.
 */
public class LateWorkerExitGetProcessor extends PassThroughNHttpGetProcessor {
  public static final String WORKER_EXITS_LATE = "workerExitsLate";

  @Override
  public void process(
      HttpRequest request,
      HttpResponse response,
      MessageContext msgContext,
      NHttpServerConnection conn,
      boolean isRestDispatching) {
    super.process(request, response, msgContext, conn, isRestDispatching);
    if (request.getRequestLine().getUri().contains(WORKER_EXITS_LATE)) {
      // the connection drops its response once the response has been written in full
      long deadline = System.nanoTime() + SECONDS.toNanos(10);
      while (conn.getHttpResponse() != null && System.nanoTime() < deadline) {
        try {
          Thread.sleep(1);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }
}
