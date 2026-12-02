package probe;

import static java.util.concurrent.TimeUnit.SECONDS;

import datadog.trace.api.CorrelationIdentifier;
import datadog.trace.api.Trace;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.ejb.AsyncResult;
import javax.ejb.Asynchronous;
import javax.ejb.Stateless;
import javax.ejb.TransactionAttribute;
import javax.ejb.TransactionAttributeType;

/** Asynchronous T3 scenarios: EJB @Asynchronous (Future and void) and an executor inside the bean. */
@Stateless(mappedName = "t3Async")
@TransactionAttribute(TransactionAttributeType.NOT_SUPPORTED)
public class AsyncEchoBean implements AsyncEcho {
  private static volatile Echo syncDownstream;
  private static volatile AsyncEcho asyncDownstream;
  private static final ConcurrentHashMap<String, String> RECORDED = new ConcurrentHashMap<>();
  private static final ExecutorService POOL = Executors.newFixedThreadPool(2);

  @Override
  public void prepare(String providerUrl) throws Exception {
    syncDownstream = Lookup.echo(providerUrl);
    asyncDownstream = Lookup.asyncEcho(providerUrl);
  }

  @Override
  @Asynchronous
  @Trace(operationName = "probe.async.nested")
  public Future<String> asyncNested() {
    return new AsyncResult<>(CorrelationIdentifier.getTraceId() + "|" + syncDownstream.read());
  }

  @Override
  @Asynchronous
  @Trace(operationName = "probe.async.void")
  public void fireAndForget(String marker) {
    RECORDED.put(marker, CorrelationIdentifier.getTraceId());
  }

  @Override
  public String recorded(String marker) {
    return RECORDED.get(marker);
  }

  @Override
  @Trace(operationName = "probe.exec.parent")
  public String executorNested() throws Exception {
    return POOL.submit(new Task()).get(30, SECONDS);
  }

  static final class Task implements Callable<String> {
    @Override
    @Trace(operationName = "probe.exec.task")
    public String call() {
      return CorrelationIdentifier.getTraceId() + "|" + syncDownstream.read();
    }
  }

  @Override
  @Asynchronous
  @Trace(operationName = "probe.async.chain")
  public Future<String> asyncChain() throws Exception {
    return new AsyncResult<>(
        CorrelationIdentifier.getTraceId() + "|" + asyncDownstream.asyncLeaf().get(30, SECONDS));
  }

  @Override
  @Asynchronous
  @Trace(operationName = "probe.async.leaf")
  public Future<String> asyncLeaf() {
    return new AsyncResult<>(CorrelationIdentifier.getTraceId());
  }
}
