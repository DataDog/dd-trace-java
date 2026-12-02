package probe;

import static java.util.concurrent.TimeUnit.SECONDS;

import datadog.trace.api.CorrelationIdentifier;
import datadog.trace.api.Trace;
import java.util.UUID;

/** Drives the asynchronous scenarios; span relationships are checked from the printed traces. */
public class AsyncCaller {
  public static void main(String[] args) throws Exception {
    AsyncEcho server = Lookup.asyncEcho("t3://127.0.0.1:7001");
    server.prepare("t3://127.0.0.1:7002");
    report("async-future", asyncFuture(server));
    report("async-void", asyncVoid(server));
    report("executor", executor(server));
    report("async-chain", asyncChain(server));
    System.out.println("T3 async probe completed");
  }

  /** Fails unless the server-side invocation ran in the caller's trace. */
  private static void report(String scenario, String[] ids) {
    System.out.println("ASYNC " + scenario + " caller=" + ids[0] + " observed=" + ids[1]);
    if ("0".equals(ids[0]) || !ids[1].startsWith(ids[0])) {
      throw new AssertionError(scenario + " ran outside the caller trace: " + ids[1]);
    }
  }

  @Trace(operationName = "probe.async.caller")
  static String[] asyncFuture(AsyncEcho server) throws Exception {
    return new String[] {CorrelationIdentifier.getTraceId(), server.asyncNested().get(60, SECONDS)};
  }

  @Trace(operationName = "probe.async.void.caller")
  static String[] asyncVoid(AsyncEcho server) throws Exception {
    String marker = UUID.randomUUID().toString();
    server.fireAndForget(marker);
    String recorded = null;
    for (int i = 0; i < 100 && (recorded = server.recorded(marker)) == null; i++) {
      Thread.sleep(100);
    }
    return new String[] {CorrelationIdentifier.getTraceId(), String.valueOf(recorded)};
  }

  @Trace(operationName = "probe.exec.caller")
  static String[] executor(AsyncEcho server) throws Exception {
    return new String[] {CorrelationIdentifier.getTraceId(), server.executorNested()};
  }

  @Trace(operationName = "probe.async.chain.caller")
  static String[] asyncChain(AsyncEcho server) throws Exception {
    return new String[] {CorrelationIdentifier.getTraceId(), server.asyncChain().get(60, SECONDS)};
  }
}
