package datadog.trace.instrumentation.vertx_grpcio;

import static datadog.trace.instrumentation.grpc.server.GrpcServerDecorator.DECORATE;

import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.instrumentation.grpc.server.TracingServerInterceptor;
import io.grpc.Context;
import io.grpc.Status;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeoutException;

public final class VertxGrpcTracingServerInterceptor extends TracingServerInterceptor {
  public static final VertxGrpcTracingServerInterceptor INSTANCE =
      new VertxGrpcTracingServerInterceptor();

  private VertxGrpcTracingServerInterceptor() {}

  @Override
  protected CallCompletion newCallCompletion(AgentSpan span) {
    Context context = Context.current();
    return context.getDeadline() == null ? null : new DeadlineCompletion(span, context);
  }

  static final class DeadlineCompletion extends CallCompletion
      implements Context.CancellationListener {
    private static final Executor DIRECT_EXECUTOR =
        new Executor() {
          @Override
          public void execute(Runnable command) {
            command.run();
          }
        };

    private final Context context;
    private boolean finished;
    private boolean closeStatusReceived;
    private boolean cancelled;
    private boolean deadlineCancellation;

    DeadlineCompletion(AgentSpan span, Context context) {
      super(span);
      this.context = context;
      context.addListener(this, DIRECT_EXECUTOR);
    }

    @Override
    protected synchronized void onClose(Status status) {
      if (!finished) {
        closeStatusReceived = true;
        DECORATE.onClose(span, status);
      }
    }

    @Override
    protected synchronized void onError(Throwable error) {
      if (!finished) {
        DECORATE.onError(span, error);
      }
    }

    @Override
    protected synchronized void onCancel() {
      if (!finished && !cancelled) {
        cancelled = true;
        deadlineCancellation = context.cancellationCause() instanceof TimeoutException;
      }
    }

    @Override
    public void cancelled(Context ignored) {
      finish(null, null, true);
    }

    @Override
    protected void finish(AgentSpan errorSpan, Throwable error) {
      finish(errorSpan, error, false);
    }

    private void finish(AgentSpan errorSpan, Throwable error, boolean fromContextCancellation) {
      synchronized (this) {
        boolean expired = context.cancellationCause() instanceof TimeoutException;
        if (finished
            || (fromContextCancellation && (closeStatusReceived || cancelled || !expired))) {
          return;
        }
        if (!span.phasedFinish()) {
          return;
        }
        finished = true;
        if (error != null) {
          DECORATE.onError(errorSpan, error);
        }
        // A bridge timeout can end HTTP directly, bypassing ServerCall.close and its listener.
        if (!closeStatusReceived) {
          if (cancelled ? deadlineCancellation : expired) {
            DECORATE.onStatus(span, Status.DEADLINE_EXCEEDED);
          } else if (cancelled) {
            span.setTag("canceled", true);
          }
        }
      }
      context.removeListener(this);
      publishSpan();
    }
  }
}
