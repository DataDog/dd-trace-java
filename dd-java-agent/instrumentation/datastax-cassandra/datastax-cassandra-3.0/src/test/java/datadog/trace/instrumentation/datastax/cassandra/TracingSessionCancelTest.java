package datadog.trace.instrumentation.datastax.cassandra;

import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.datastax.driver.core.ResultSet;
import com.datastax.driver.core.ResultSetFuture;
import com.datastax.driver.core.Session;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import java.lang.reflect.Proxy;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class TracingSessionCancelTest extends AbstractInstrumentationTest {

  @Test
  void cancelledQueryIsTaggedWithoutAnError() {
    ResultSetFuture pending = new PendingResultSetFuture();
    Session session =
        (Session)
            Proxy.newProxyInstance(
                Session.class.getClassLoader(),
                new Class<?>[] {Session.class},
                (proxy, method, args) -> "executeAsync".equals(method.getName()) ? pending : null);

    new TracingSession(session, "localhost").executeAsync("SELECT 1").cancel(true);

    assertTraces(
        trace(
            span().root().resourceName("SELECT ?"::contentEquals).type("cassandra").error(false)));
    assertEquals(true, writer.firstTrace().get(0).getTag("db.command.cancelled"));
  }

  /** A query that never completes unless it is cancelled. */
  private static final class PendingResultSetFuture
      extends SimpleForwardingListenableFuture<ResultSet> implements ResultSetFuture {
    PendingResultSetFuture() {
      super(SettableFuture.create());
    }

    @Override
    public ResultSet getUninterruptibly() {
      throw new UnsupportedOperationException();
    }

    @Override
    public ResultSet getUninterruptibly(long timeout, TimeUnit unit) {
      throw new UnsupportedOperationException();
    }
  }
}
