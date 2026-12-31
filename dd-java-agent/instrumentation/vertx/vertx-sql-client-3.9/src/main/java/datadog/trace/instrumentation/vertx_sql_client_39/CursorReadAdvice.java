package datadog.trace.instrumentation.vertx_sql_client_39;

import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromContext;
import static datadog.trace.instrumentation.vertx_sql_client_39.VertxSqlClientDecorator.DECORATE;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.api.Pair;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import io.vertx.core.AsyncResult;
import io.vertx.core.Handler;
import io.vertx.sqlclient.PreparedStatement;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;

public class CursorReadAdvice {
  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static ContextScope beforeRead(
      @Advice.Argument(value = 1, readOnly = false) Handler<AsyncResult<RowSet<Row>>> handler,
      @Advice.FieldValue(value = "ps", typing = Assigner.Typing.DYNAMIC)
          final PreparedStatement ps) {
    if (handler instanceof QueryResultHandlerWrapper) {
      return null;
    }
    final Context parentContext = currentContext();
    final AgentSpan parentSpan = spanFromContext(parentContext);
    final ContextContinuation parentContinuation =
        null == parentSpan ? null : parentContext.capture();
    final AgentSpan clientSpan =
        DECORATE.startAndDecorateSpanForStatement(
            ps, InstrumentationContext.get(PreparedStatement.class, Pair.class), true);
    if (null == clientSpan) {
      return null;
    }
    handler = new QueryResultHandlerWrapper<>(handler, clientSpan, parentContinuation);

    return parentContext.with(clientSpan).attach();
  }

  @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
  public static void afterRead(
      @Advice.Thrown final Throwable throwable, @Advice.Enter final ContextScope clientScope) {
    if (null != clientScope) {
      clientScope.close();
    }
  }
}
