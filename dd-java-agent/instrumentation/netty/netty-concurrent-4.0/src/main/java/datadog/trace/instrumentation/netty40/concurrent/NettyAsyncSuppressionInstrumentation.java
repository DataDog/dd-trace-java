package datadog.trace.instrumentation.netty40.concurrent;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.isTypeInitializer;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.async.AsyncPropagationSuppressingInstrumentation;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

/** Prevents Netty's internal connection and timeout tasks from retaining request context. */
@AutoService(InstrumenterModule.class)
public final class NettyAsyncSuppressionInstrumentation
    extends AsyncPropagationSuppressingInstrumentation implements Instrumenter.ForKnownTypes {

  private static final String NIO_UNSAFE =
      "io.netty.channel.nio.AbstractNioChannel$AbstractNioUnsafe";
  private static final String GRPC_NIO_UNSAFE =
      "io.grpc.netty.shaded.io.netty.channel.nio.AbstractNioChannel$AbstractNioUnsafe";
  private static final String EPOLL_UNSAFE =
      "io.netty.channel.epoll.AbstractEpollChannel$AbstractEpollUnsafe";
  private static final String GRPC_EPOLL_UNSAFE =
      "io.grpc.netty.shaded.io.netty.channel.epoll.AbstractEpollChannel$AbstractEpollUnsafe";
  private static final String KQUEUE_UNSAFE =
      "io.netty.channel.kqueue.AbstractKQueueChannel$AbstractKQueueUnsafe";
  private static final String GRPC_KQUEUE_UNSAFE =
      "io.grpc.netty.shaded.io.netty.channel.kqueue.AbstractKQueueChannel$AbstractKQueueUnsafe";
  private static final String WRITE_TIMEOUT_HANDLER =
      "io.netty.handler.timeout.WriteTimeoutHandler";
  private static final String GLOBAL_EVENT_EXECUTOR =
      "io.netty.util.concurrent.GlobalEventExecutor";
  private static final String GRPC_GLOBAL_EVENT_EXECUTOR =
      "io.grpc.netty.shaded.io.netty.util.concurrent.GlobalEventExecutor";
  private static final String COUCHBASE_GLOBAL_EVENT_EXECUTOR =
      "com.couchbase.client.deps.io.netty.util.concurrent.GlobalEventExecutor";
  private static final String IDLE_STATE_HANDLER = "io.netty.handler.timeout.IdleStateHandler";
  private static final String GRPC_IDLE_STATE_HANDLER =
      "io.grpc.netty.shaded.io.netty.handler.timeout.IdleStateHandler";

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
      NIO_UNSAFE,
      GRPC_NIO_UNSAFE,
      EPOLL_UNSAFE,
      GRPC_EPOLL_UNSAFE,
      KQUEUE_UNSAFE,
      GRPC_KQUEUE_UNSAFE,
      WRITE_TIMEOUT_HANDLER,
      GLOBAL_EVENT_EXECUTOR,
      GRPC_GLOBAL_EVENT_EXECUTOR,
      COUCHBASE_GLOBAL_EVENT_EXECUTOR,
      IDLE_STATE_HANDLER,
      GRPC_IDLE_STATE_HANDLER
    };
  }

  @Override
  protected ElementMatcher<? super MethodDescription> suppressedMethods() {
    return named("connect")
        .and(
            isDeclaredBy(
                namedOneOf(
                    NIO_UNSAFE,
                    GRPC_NIO_UNSAFE,
                    EPOLL_UNSAFE,
                    GRPC_EPOLL_UNSAFE,
                    KQUEUE_UNSAFE,
                    GRPC_KQUEUE_UNSAFE)))
        .or(named("scheduleTimeout").and(isDeclaredBy(named(WRITE_TIMEOUT_HANDLER))))
        .or(
            isTypeInitializer()
                .and(
                    isDeclaredBy(
                        namedOneOf(
                            GLOBAL_EVENT_EXECUTOR,
                            GRPC_GLOBAL_EVENT_EXECUTOR,
                            COUCHBASE_GLOBAL_EVENT_EXECUTOR))))
        .or(
            named("initialize")
                .and(returns(void.class))
                .and(
                    takesArgument(
                        0,
                        namedOneOf(
                            "io.netty.channel.ChannelHandlerContext",
                            "io.grpc.netty.shaded.io.netty.channel.ChannelHandlerContext")))
                .and(isDeclaredBy(namedOneOf(IDLE_STATE_HANDLER, GRPC_IDLE_STATE_HANDLER))));
  }
}
