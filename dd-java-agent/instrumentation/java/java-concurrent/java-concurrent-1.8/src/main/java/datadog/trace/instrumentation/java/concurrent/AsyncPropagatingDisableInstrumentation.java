package datadog.trace.instrumentation.java.concurrent;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.extendsClass;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.nameEndsWith;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.nameStartsWith;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.isContextCaptureEnabled;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.setContextCaptureEnabled;
import static datadog.trace.instrumentation.java.concurrent.ConcurrentInstrumentationNames.EXECUTOR_INSTRUMENTATION_NAME;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.isTypeInitializer;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.java.concurrent.PeriodicTick;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Sometimes classes do lazy initialization for scheduling of tasks. If this is done during a trace
 * it can cause the trace to never be reported. Add matchers below to disable context capture during
 * this period.
 */
@AutoService(InstrumenterModule.class)
public final class AsyncPropagatingDisableInstrumentation extends InstrumenterModule.ContextTracking
    implements Instrumenter.CanShortcutTypeMatching, Instrumenter.HasMethodAdvice {

  public AsyncPropagatingDisableInstrumentation() {
    super(EXECUTOR_INSTRUMENTATION_NAME);
  }

  private static final ElementMatcher.Junction<TypeDescription> RX_WORKERS =
      nameStartsWith("rx.").and(extendsClass(named("rx.Scheduler$Worker")));
  private static final ElementMatcher<TypeDescription> NETTY_UNSAFE =
      namedOneOf(
          "io.netty.channel.nio.AbstractNioChannel$AbstractNioUnsafe",
          "io.grpc.netty.shaded.io.netty.channel.nio.AbstractNioChannel$AbstractNioUnsafe",
          "io.netty.channel.epoll.AbstractEpollChannel$AbstractEpollUnsafe",
          "io.grpc.netty.shaded.io.netty.channel.epoll.AbstractEpollChannel$AbstractEpollUnsafe",
          "io.netty.channel.kqueue.AbstractKQueueChannel$AbstractKQueueUnsafe",
          "io.grpc.netty.shaded.io.netty.channel.kqueue.AbstractKQueueChannel$AbstractKQueueUnsafe");
  private static final ElementMatcher<TypeDescription> GRPC_MANAGED_CHANNEL =
      nameEndsWith("io.grpc.internal.ManagedChannelImpl");
  private static final ElementMatcher<TypeDescription> REACTOR_DISABLED_TYPE_INITIALIZERS =
      namedOneOf("reactor.core.scheduler.SchedulerTask", "reactor.core.scheduler.WorkerTask");
  private static final ElementMatcher<TypeDescription> RXJAVA2_DISABLED_TYPE_INITIALIZERS =
      named("io.reactivex.internal.schedulers.AbstractDirectTask");

  /**
   * RxJava 3's AbstractDirectTask creates FINISHED/DISPOSED sentinel FutureTask instances in its
   * static initializer.
   */
  private static final ElementMatcher<TypeDescription> RXJAVA3_DISABLED_TYPE_INITIALIZERS =
      named("io.reactivex.rxjava3.internal.schedulers.AbstractDirectTask");

  private static final ElementMatcher<TypeDescription> NETTY_GLOBAL_EVENT_EXECUTOR =
      namedOneOf(
          "io.netty.util.concurrent.GlobalEventExecutor",
          "io.grpc.netty.shaded.io.netty.util.concurrent.GlobalEventExecutor",
          "com.couchbase.client.deps.io.netty.util.concurrent.GlobalEventExecutor");
  private static final ElementMatcher<TypeDescription> NETTY_IDLE_STATE_HANDLER =
      namedOneOf(
          "io.netty.handler.timeout.IdleStateHandler",
          "io.grpc.netty.shaded.io.netty.handler.timeout.IdleStateHandler");
  private static final ElementMatcher<TypeDescription> JAVA_HTTP_CLIENT =
      extendsClass(named("java.net.http.HttpClient"));
  private static final String LETTUCE_HANDSHAKE_HANDLER =
      "io.lettuce.core.protocol.RedisHandshakeHandler";
  private static final ElementMatcher<TypeDescription> PEKKO_HTTP_STREAM_STAGE =
      nameStartsWith("org.apache.pekko.http.impl.util.StreamUtils$")
          .and(extendsClass(named("org.apache.pekko.stream.stage.GraphStageLogic")));

  @Override
  public boolean onlyMatchKnownTypes() {
    return false; // known type list is not complete, so always expand search to consider hierarchy
  }

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
      "rx.internal.operators.OperatorTimeoutBase",
      "com.amazonaws.http.timers.request.HttpRequestTimer",
      "io.netty.handler.timeout.WriteTimeoutHandler",
      "java.util.concurrent.ScheduledThreadPoolExecutor",
      "io.netty.channel.nio.AbstractNioChannel$AbstractNioUnsafe",
      "io.grpc.netty.shaded.io.netty.channel.nio.AbstractNioChannel$AbstractNioUnsafe",
      "io.netty.channel.epoll.AbstractEpollChannel$AbstractEpollUnsafe",
      "io.grpc.netty.shaded.io.netty.channel.epoll.AbstractEpollChannel$AbstractEpollUnsafe",
      "io.netty.channel.kqueue.AbstractKQueueChannel$AbstractKQueueUnsafe",
      "io.grpc.netty.shaded.io.netty.channel.kqueue.AbstractKQueueChannel$AbstractKQueueUnsafe",
      "rx.internal.util.ObjectPool",
      "io.grpc.internal.ServerImpl$ServerTransportListenerImpl",
      "okhttp3.ConnectionPool",
      "okhttp3.internal.connection.RealConnectionPool",
      "com.squareup.okhttp.ConnectionPool",
      "org.elasticsearch.transport.netty4.Netty4TcpChannel",
      "org.springframework.cglib.core.internal.LoadingCache",
      "com.datastax.oss.driver.internal.core.channel.DefaultWriteCoalescer$Flusher",
      "com.datastax.oss.driver.api.core.session.SessionBuilder",
      "org.jvnet.hk2.internal.ServiceLocatorImpl",
      "com.zaxxer.hikari.pool.HikariPool",
      "net.sf.ehcache.store.disk.DiskStorageFactory",
      "org.springframework.jms.listener.DefaultMessageListenerContainer",
      "org.apache.activemq.broker.TransactionBroker",
      "com.mongodb.internal.connection.DefaultConnectionPool$AsyncWorkManager",
      "io.reactivex.internal.schedulers.AbstractDirectTask",
      "io.reactivex.rxjava3.internal.schedulers.AbstractDirectTask",
      "jdk.internal.net.http.HttpClientImpl",
      LETTUCE_HANDSHAKE_HANDLER,
      "io.netty.util.concurrent.GlobalEventExecutor",
      "io.grpc.netty.shaded.io.netty.util.concurrent.GlobalEventExecutor",
      "com.couchbase.client.deps.io.netty.util.concurrent.GlobalEventExecutor",
      "io.netty.handler.timeout.IdleStateHandler",
      "io.grpc.netty.shaded.io.netty.handler.timeout.IdleStateHandler",
      "com.linecorp.armeria.client.HttpClientFactory",
      "com.linecorp.armeria.client.HttpChannelPool",
      "akka.http.impl.engine.server.HttpServerBluePrint$TimeoutAccessImpl",
      "org.jboss.as.ejb3.timerservice.TimerServiceImpl"
    };
  }

  @Override
  public String hierarchyMarkerType() {
    return null; // no particular marker type
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return RX_WORKERS
        .or(GRPC_MANAGED_CHANNEL)
        .or(REACTOR_DISABLED_TYPE_INITIALIZERS)
        .or(RXJAVA2_DISABLED_TYPE_INITIALIZERS)
        .or(RXJAVA3_DISABLED_TYPE_INITIALIZERS)
        .or(JAVA_HTTP_CLIENT)
        .or(PEKKO_HTTP_STREAM_STAGE);
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    String advice = getClass().getName() + "$DisableAsyncAdvice";
    // EJB calendar timers recur through one-shot Timer.schedule calls. Each timeout must run
    // independently instead of passing the request context to every subsequent timeout.
    transformer.applyAdvice(
        named("scheduleTimeout")
            .and(isDeclaredBy(named("org.jboss.as.ejb3.timerservice.TimerServiceImpl"))),
        advice);
    // Timeout cancellation is housekeeping; its request-entity future may never complete.
    transformer.applyAdvice(
        named("clear")
            .and(takesNoArguments())
            .and(
                isDeclaredBy(
                    named("akka.http.impl.engine.server.HttpServerBluePrint$TimeoutAccessImpl"))),
        advice);
    transformer.applyAdvice(named("schedulePeriodically").and(isDeclaredBy(RX_WORKERS)), advice);
    transformer.applyAdvice(
        named("call").and(isDeclaredBy(named("rx.internal.operators.OperatorTimeoutBase"))),
        advice);
    transformer.applyAdvice(named("connect").and(isDeclaredBy(NETTY_UNSAFE)), advice);
    transformer.applyAdvice(
        named("init")
            .and(isDeclaredBy(named("io.grpc.internal.ServerImpl$ServerTransportListenerImpl"))),
        advice);
    transformer.applyAdvice(
        named("startTimer")
            .and(isDeclaredBy(named("com.amazonaws.http.timers.request.HttpRequestTimer"))),
        advice);
    transformer.applyAdvice(
        named("scheduleTimeout")
            .and(isDeclaredBy(named("io.netty.handler.timeout.WriteTimeoutHandler"))),
        advice);
    transformer.applyAdvice(
        named("rescheduleIdleTimer").and(isDeclaredBy(GRPC_MANAGED_CHANNEL)), advice);
    transformer.applyAdvice(
        namedOneOf("scheduleAtFixedRate", "scheduleWithFixedDelay")
            .and(isDeclaredBy(named("java.util.concurrent.ScheduledThreadPoolExecutor"))),
        getClass().getName() + "$DisablePeriodicAdvice");
    transformer.applyAdvice(
        named("start").and(isDeclaredBy(named("rx.internal.util.ObjectPool"))), advice);
    transformer.applyAdvice(
        namedOneOf("addConnection", "put")
            .and(isDeclaredBy(named("com.squareup.okhttp.ConnectionPool"))),
        advice);
    transformer.applyAdvice(
        named("put").and(isDeclaredBy(named("okhttp3.ConnectionPool"))), advice);
    transformer.applyAdvice(
        named("put").and(isDeclaredBy(named("okhttp3.internal.connection.RealConnectionPool"))),
        advice);
    transformer.applyAdvice(
        named("sendMessage")
            .and(isDeclaredBy(named("org.elasticsearch.transport.netty4.Netty4TcpChannel"))),
        advice);
    transformer.applyAdvice(
        named("createEntry")
            .and(isDeclaredBy(named("org.springframework.cglib.core.internal.LoadingCache"))),
        advice);
    transformer.applyAdvice(
        named("runOnEventLoop")
            .and(
                isDeclaredBy(
                    named(
                        "com.datastax.oss.driver.internal.core.channel.DefaultWriteCoalescer$Flusher"))),
        advice);
    transformer.applyAdvice(
        named("buildAsync")
            .and(isDeclaredBy(named("com.datastax.oss.driver.api.core.session.SessionBuilder"))),
        advice);
    transformer.applyAdvice(
        namedOneOf("getInjecteeDescriptor", "getService")
            .and(isDeclaredBy(named("org.jvnet.hk2.internal.ServiceLocatorImpl"))),
        advice);
    transformer.applyAdvice(
        named("getConnection").and(isDeclaredBy(named("com.zaxxer.hikari.pool.HikariPool"))),
        advice);
    transformer.applyAdvice(
        named("schedule").and(isDeclaredBy(named("net.sf.ehcache.store.disk.DiskStorageFactory"))),
        advice);
    transformer.applyAdvice(
        named("doRescheduleTask")
            .and(
                isDeclaredBy(
                    named("org.springframework.jms.listener.DefaultMessageListenerContainer"))),
        advice);
    transformer.applyAdvice(
        named("beginTransaction")
            .and(isDeclaredBy(named("org.apache.activemq.broker.TransactionBroker"))),
        advice);
    transformer.applyAdvice(
        named("initUnlessClosed")
            .and(
                isDeclaredBy(
                    named(
                        "com.mongodb.internal.connection.DefaultConnectionPool$AsyncWorkManager"))),
        advice);
    transformer.applyAdvice(
        isTypeInitializer().and(isDeclaredBy(REACTOR_DISABLED_TYPE_INITIALIZERS)), advice);
    transformer.applyAdvice(
        isTypeInitializer().and(isDeclaredBy(RXJAVA2_DISABLED_TYPE_INITIALIZERS)), advice);
    transformer.applyAdvice(
        isTypeInitializer().and(isDeclaredBy(RXJAVA3_DISABLED_TYPE_INITIALIZERS)), advice);
    transformer.applyAdvice(
        isTypeInitializer().and(isDeclaredBy(NETTY_GLOBAL_EVENT_EXECUTOR)), advice);
    transformer.applyAdvice(
        named("initialize")
            .and(returns(void.class))
            .and(
                takesArgument(
                    0,
                    namedOneOf(
                        "io.netty.channel.ChannelHandlerContext",
                        "io.grpc.netty.shaded.io.netty.channel.ChannelHandlerContext")))
            .and(isDeclaredBy(NETTY_IDLE_STATE_HANDLER)),
        advice);
    transformer.applyAdvice(namedOneOf("sendAsync").and(isDeclaredBy(JAVA_HTTP_CLIENT)), advice);
    transformer.applyAdvice(
        named("channelRegistered").and(isDeclaredBy(named(LETTUCE_HANDSHAKE_HANDLER))), advice);
    transformer.applyAdvice(
        named("preStart").and(takesNoArguments()).and(isDeclaredBy(PEKKO_HTTP_STREAM_STAGE)),
        advice);
    // armeria runs its own codec/pipeline, so the active request span captured during connection
    // pool creation and channel connect will have no consumers.
    transformer.applyAdvice(
        named("pool").and(isDeclaredBy(named("com.linecorp.armeria.client.HttpClientFactory"))),
        advice);
    transformer.applyAdvice(
        named("connect").and(isDeclaredBy(named("com.linecorp.armeria.client.HttpChannelPool"))),
        advice);
  }

  /**
   * {@link DisableAsyncAdvice} for the periodic schedule methods, which also gives each run of a
   * task scheduled from a sampled CPA task a CPA task of its own, see {@link PeriodicTick}.
   */
  public static class DisablePeriodicAdvice {

    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static boolean before(@Advice.Argument(value = 0, readOnly = false) Runnable command) {
      if (LogicalTasks.CONFIGURED) {
        command = PeriodicTick.wrapIfSampled(command);
      }
      if (isContextCaptureEnabled()) {
        setContextCaptureEnabled(false);
        return true;
      }
      return false;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void after(@Advice.Enter boolean wasDisabled) {
      if (wasDisabled) {
        setContextCaptureEnabled(true);
      }
    }
  }

  public static class DisableAsyncAdvice {

    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static boolean before() {
      if (isContextCaptureEnabled()) {
        setContextCaptureEnabled(false);
        return true;
      }
      return false;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void after(@Advice.Enter boolean wasDisabled) {
      if (wasDisabled) {
        setContextCaptureEnabled(true);
      }
    }
  }
}
