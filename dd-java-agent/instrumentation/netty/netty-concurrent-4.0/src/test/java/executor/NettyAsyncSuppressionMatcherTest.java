package executor;

import static java.util.Collections.singletonList;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import datadog.trace.instrumentation.netty40.concurrent.NettyAsyncSuppressionInstrumentation;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.Test;

class NettyAsyncSuppressionMatcherTest {
  private static final String NETTY = "io.netty.";
  private static final String GRPC_NETTY = "io.grpc.netty.shaded.io.netty.";
  private static final String NIO_UNSAFE = "channel.nio.AbstractNioChannel$AbstractNioUnsafe";
  private static final String EPOLL_UNSAFE =
      "channel.epoll.AbstractEpollChannel$AbstractEpollUnsafe";
  private static final String KQUEUE_UNSAFE =
      "channel.kqueue.AbstractKQueueChannel$AbstractKQueueUnsafe";
  private static final String GLOBAL_EVENT_EXECUTOR = "util.concurrent.GlobalEventExecutor";
  private static final String IDLE_STATE_HANDLER = "handler.timeout.IdleStateHandler";
  private static final String WRITE_TIMEOUT_HANDLER = "handler.timeout.WriteTimeoutHandler";
  private final TypePool types = TypePool.Default.of(getClass().getClassLoader());
  private final List<String> knownTypes;
  private final ElementMatcher<? super MethodDescription> matcher;

  NettyAsyncSuppressionMatcherTest() {
    NettyAsyncSuppressionInstrumentation instrumentation =
        new NettyAsyncSuppressionInstrumentation();
    knownTypes = Arrays.asList(instrumentation.knownMatchingTypes());
    AtomicReference<ElementMatcher<? super MethodDescription>> registered = new AtomicReference<>();
    instrumentation.methodAdvice((methods, advice, additionalAdvice) -> registered.set(methods));
    matcher = registered.get();
  }

  @Test
  void matchesPlainAndShadedGlobalExecutorInitialization() {
    for (String prefix : Arrays.asList(NETTY, GRPC_NETTY)) {
      TypeDescription executor = knownType(prefix + GLOBAL_EVENT_EXECUTOR);
      // Byte Buddy describes type initializers separately from declared methods.
      assertTrue(matcher.matches(new MethodDescription.Latent.TypeInitializer(executor)));
      assertFalse(matcher.matches(declaredMethod(executor, "execute")));
    }
  }

  @Test
  void matchesConnectOnExactUnsafeTypes() {
    for (String type :
        Arrays.asList(NETTY + NIO_UNSAFE, GRPC_NETTY + NIO_UNSAFE, GRPC_NETTY + EPOLL_UNSAFE)) {
      assertTrue(matcher.matches(declaredMethod(knownType(type), "connect")), type);
    }
    // The baseline jars lack these native transport classes.
    for (String type :
        Arrays.asList(NETTY + EPOLL_UNSAFE, NETTY + KQUEUE_UNSAFE, GRPC_NETTY + KQUEUE_UNSAFE)) {
      assertTrue(knownTypes.contains(type), type);
    }
  }

  @Test
  void matchesPlainWriteTimeoutOnly() {
    assertTrue(matcher.matches(
        declaredMethod(knownType(NETTY + WRITE_TIMEOUT_HANDLER), "scheduleTimeout")
    ));
    String shaded = GRPC_NETTY + WRITE_TIMEOUT_HANDLER;
    assertFalse(knownTypes.contains(shaded), shaded);
    assertFalse(matcher.matches(declaredMethod(types.describe(shaded).resolve(), "scheduleTimeout"))
    );
  }

  @Test
  void matchesIdleInitializationOnlyWithVoidReturnAndChannelContextFirst() {
    for (String prefix : Arrays.asList(NETTY, GRPC_NETTY)) {
      TypeDescription idle = knownType(prefix + IDLE_STATE_HANDLER);
      TypeDescription context = types.describe(prefix + "channel.ChannelHandlerContext").resolve();
      assertTrue(matcher.matches(declaredMethod(idle, "initialize")), prefix);
      assertFalse(
          matcher.matches(
              initialize(idle, void.class, TypeDescription.ForLoadedType.of(Object.class))
          ),
          prefix
      );
      assertFalse(matcher.matches(initialize(idle, boolean.class, context)), prefix);
    }
  }

  private TypeDescription knownType(String name) {
    assertTrue(knownTypes.contains(name), name);
    return types.describe(name).resolve();
  }

  private static MethodDescription declaredMethod(TypeDescription type, String name) {
    return type.getDeclaredMethods().filter(named(name)).getOnly();
  }

  private static MethodDescription initialize(
      TypeDescription declaringType,
      Class<?> returnType,
      TypeDescription firstArgument
  ) {
    return new MethodDescription.Latent(
        declaringType,
        new MethodDescription.Token(
            "initialize",
            0,
            TypeDescription.ForLoadedType.of(returnType).asGenericType(),
            singletonList(firstArgument.asGenericType())
        )
    );
  }
}
