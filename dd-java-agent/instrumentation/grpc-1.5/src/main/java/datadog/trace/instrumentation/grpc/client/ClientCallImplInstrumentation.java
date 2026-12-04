package datadog.trace.instrumentation.grpc.client;

import static datadog.trace.agent.tooling.InstrumenterModule.TargetSystem.CONTEXT_TRACKING;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.instrumentation.grpc.client.GrpcClientDecorator.DECORATE;
import static datadog.trace.instrumentation.grpc.client.GrpcInjectAdapter.SETTER;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.annotation.AppliesOn;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import io.grpc.ClientCall;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import net.bytebuddy.asm.Advice;

public final class ClientCallImplInstrumentation
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  @Override
  public String instrumentedType() {
    return "io.grpc.internal.ClientCallImpl";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(isConstructor(), getClass().getName() + "$Capture");
    if (LogicalTasks.CONFIGURED) {
      transformer.applyAdvices(
          named("start").and(isMethod()),
          getClass().getName() + "$Start",
          getClass().getName() + "$StartContextPropagationAdvice",
          getClass().getName() + "$StartLogicalTask");
    } else {
      transformer.applyAdvices(
          named("start").and(isMethod()),
          getClass().getName() + "$Start",
          getClass().getName() + "$StartContextPropagationAdvice");
    }
    transformer.applyAdvice(named("cancel").and(isMethod()), getClass().getName() + "$Cancel");
    transformer.applyAdvice(
        named("request")
            .and(isMethod())
            .and(takesArguments(int.class))
            .or(isMethod().and(named("halfClose").and(takesArguments(0)))),
        getClass().getName() + "$ActivateSpan");
    if (LogicalTasks.CONFIGURED) {
      transformer.applyAdvice(
          named("request").and(isMethod()).and(takesArguments(int.class)),
          getClass().getName() + "$RequestLogicalTask");
    }
    if (LogicalTasks.CONFIGURED) {
      transformer.applyAdvice(
          named("halfClose").and(isMethod()).and(takesArguments(0)),
          getClass().getName() + "$HalfCloseLogicalTask");
      transformer.applyAdvice(
          named("sendMessage").and(isMethod()), getClass().getName() + "$SendMessageLogicalTask");
    }
    transformer.applyAdvice(
        named("sendMessage").and(isMethod()), getClass().getName() + "$SendMessage");
    transformer.applyAdvice(
        named("closeObserver").and(takesArguments(3)), getClass().getName() + "$CloseObserver");
  }

  public static final class Capture {
    @Advice.OnMethodExit
    public static void capture(
        @Advice.This io.grpc.ClientCall<?, ?> call,
        @Advice.Argument(0) MethodDescriptor<?, ?> method) {
      AgentSpan span = DECORATE.startCall(method);
      if (null != span) {
        InstrumentationContext.get(ClientCall.class, AgentSpan.class).put(call, span);
      }
    }
  }

  public static final class Start {
    @Advice.OnMethodEnter
    public static ContextScope before(
        @Advice.This ClientCall<?, ?> call,
        @Advice.Argument(1) Metadata headers,
        @Advice.Local("$$ddSpan") AgentSpan span) {
      span = InstrumentationContext.get(ClientCall.class, AgentSpan.class).get(call);
      if (null != span) {
        return activateSpan(span);
      }
      return null;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void after(
        @Advice.Enter ContextScope scope,
        @Advice.Thrown Throwable error,
        @Advice.Local("$$ddSpan") AgentSpan span)
        throws Throwable {
      if (null != scope) {
        scope.close();
      }
      if (null != error && null != span) {
        DECORATE.onError(span, error);
        DECORATE.beforeFinish(span);
        span.finish();
        throw error;
      }
    }
  }

  @AppliesOn(CONTEXT_TRACKING)
  public static final class StartContextPropagationAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void before(@Advice.Argument(1) Metadata headers) {
      AgentSpan span = activeSpan();
      if (span == null) {
        return;
      }
      DECORATE.injectContext(span, headers, SETTER);
    }
  }

  /**
   * CPA only: forks the call's remote call task from the task that issues it. Its listener's
   * callbacks run in it, so transport threads do not run the issuing task.
   */
  public static final class StartLogicalTask {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void before(
        @Advice.This ClientCall<?, ?> call,
        @Advice.FieldValue("method") MethodDescriptor<?, ?> method) {
      if (!LogicalTasks.hasLiveTraces()) {
        return;
      }
      AgentSpan span = InstrumentationContext.get(ClientCall.class, AgentSpan.class).get(call);
      if (span != null) {
        // the call span is a child of the issuing context: same trace, and the issuer's task
        LogicalTask task =
            LogicalTasks.forkRemoteCall(span, GrpcClientDecorator.remoteCallType(method));
        if (task != null) {
          InstrumentationContext.get(
                  GrpcClientDecorator.CLIENT_CALL_IMPL, GrpcClientDecorator.LOGICAL_TASK)
              .put(call, task);
        }
      }
    }
  }

  public static final class ActivateSpan {
    @Advice.OnMethodEnter
    public static ContextScope before(@Advice.This ClientCall<?, ?> call) {
      AgentSpan span = InstrumentationContext.get(ClientCall.class, AgentSpan.class).get(call);
      if (null != span) {
        return activateSpan(span);
      }
      return null;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void after(@Advice.Enter ContextScope scope) {
      if (null != scope) {
        scope.close();
      }
    }
  }

  /**
   * CPA only: a consumer's flow-control request gates the call's next message when no demand was
   * outstanding. Every request counts as demand, so it runs on any thread while a trace is live.
   */
  public static final class RequestLogicalTask {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void before(
        @Advice.This ClientCall<?, ?> call, @Advice.Argument(0) int numMessages) {
      if (LogicalTasks.hasLiveTraces()) {
        Object task =
            InstrumentationContext.get(
                    GrpcClientDecorator.CLIENT_CALL_IMPL, GrpcClientDecorator.LOGICAL_TASK)
                .get(call);
        if (task != null) {
          LogicalTasks.onRemoteCallRequest((LogicalTask) task, numMessages);
        }
      }
    }
  }

  /** CPA only: the end of the request is sent by the calling task, which the call waited for. */
  public static final class HalfCloseLogicalTask {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void after(@Advice.This ClientCall<?, ?> call) {
      if (LogicalTasks.mayRunSampledTask()) {
        Object task =
            InstrumentationContext.get(
                    GrpcClientDecorator.CLIENT_CALL_IMPL, GrpcClientDecorator.LOGICAL_TASK)
                .get(call);
        if (task != null) {
          LogicalTasks.onRemoteCallSend((LogicalTask) task);
        }
      }
    }
  }

  /**
   * CPA only: a message of a streaming request is sent by the calling task, which the call waited
   * for. The single message of a unary or server-streaming call is covered by its halfClose.
   */
  public static final class SendMessageLogicalTask {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void after(
        @Advice.This ClientCall<?, ?> call,
        @Advice.FieldValue("method") MethodDescriptor<?, ?> method) {
      if (!method.getType().clientSendsOneMessage() && LogicalTasks.mayRunSampledTask()) {
        Object task =
            InstrumentationContext.get(
                    GrpcClientDecorator.CLIENT_CALL_IMPL, GrpcClientDecorator.LOGICAL_TASK)
                .get(call);
        if (task != null) {
          LogicalTasks.onRemoteCallSend((LogicalTask) task);
        }
      }
    }
  }

  public static final class SendMessage {
    @Advice.OnMethodEnter
    public static ContextScope before(@Advice.This ClientCall<?, ?> call) {
      // could create a message span here for the request
      AgentSpan span = InstrumentationContext.get(ClientCall.class, AgentSpan.class).get(call);
      if (span != null) {
        return activateSpan(span);
      }
      return null;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void after(@Advice.Enter ContextScope scope) {
      if (null != scope) {
        scope.close();
      }
    }
  }

  public static final class Cancel {
    @Advice.OnMethodEnter
    public static void before(
        @Advice.This ClientCall<?, ?> call, @Advice.Argument(1) Throwable cause) {
      AgentSpan span = InstrumentationContext.get(ClientCall.class, AgentSpan.class).remove(call);
      if (null != span) {
        final SocketAddress socketAddress =
            call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR);
        if (socketAddress instanceof InetSocketAddress) {
          DECORATE.onPeerConnection(span, (InetSocketAddress) socketAddress);
        }
        if (cause instanceof StatusException) {
          DECORATE.onClose(span, ((StatusException) cause).getStatus());
        }
        span.finish();
      }
    }
  }

  public static final class CloseObserver {
    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void closeObserver(
        @Advice.This ClientCall<?, ?> call, @Advice.Argument(1) Status status) {
      AgentSpan span = InstrumentationContext.get(ClientCall.class, AgentSpan.class).remove(call);
      if (null != span) {
        final SocketAddress socketAddress =
            call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR);
        if (socketAddress instanceof InetSocketAddress) {
          DECORATE.onPeerConnection(span, (InetSocketAddress) socketAddress);
        }
        DECORATE.onClose(span, status);
        span.finish();
      }
    }
  }
}
