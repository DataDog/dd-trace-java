package datadog.trace.instrumentation.rabbitmq.amqp;

import static datadog.trace.agent.test.assertions.SpanMatcher.span;
import static datadog.trace.agent.test.assertions.TraceMatcher.trace;
import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import datadog.trace.bootstrap.InstrumentationErrors;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.implementation.StubMethod;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;
import rabbitmq.TestChannel;

class RabbitChannelCallDepthTest extends AbstractInstrumentationTest {
  @AfterEach
  void resetCallDepth() {
    CallDepthThreadLocalMap.reset(Channel.class);
  }

  @TableTest({
    "operation | failingGetter  ",
    "command   | getConnection  ",
    "command   | getPort        ",
    "command   | getAddress     ",
    "publish   | getConnection  ",
    "publish   | getPort        ",
    "publish   | getAddress     ",
    "publish   | getDeliveryMode"
  })
  void entryFailureDoesNotSuppressLaterSpans(String operation, String failingGetter)
      throws Exception {
    TestChannel channel = newChannel(failingGetter);
    AMQP.BasicProperties properties =
        new AMQP.BasicProperties() {
          @Override
          public Integer getDeliveryMode() {
            if (failingGetter.equals("getDeliveryMode")) {
              throw new IllegalStateException("getDeliveryMode failed");
            }
            return null;
          }
        };

    invoke(channel, operation, properties);
    assertExpectedEntryFailure(failingGetter);

    assertEquals(1, channel.calls, "Entry advice must let the library method run");
    assertEquals(0, CallDepthThreadLocalMap.getCallDepth(Channel.class));

    channel.connection = () -> connection(null);
    invoke(channel, operation, new AMQP.BasicProperties());

    assertEquals(2, channel.calls);
    assertEquals(0, CallDepthThreadLocalMap.getCallDepth(Channel.class));
    assertTraces(trace(span().root().type("queue").resourceName(resourceName(operation))));
  }

  @ParameterizedTest
  @ValueSource(strings = {"command", "publish"})
  void libraryExceptionIsPreservedAfterEntryFailure(String operation) throws Exception {
    TestChannel channel = newChannel("getConnection");
    IllegalArgumentException failure = new IllegalArgumentException("Library method failed");
    channel.onCall =
        () -> {
          throw failure;
        };

    assertSame(
        failure,
        assertThrows(
            IllegalArgumentException.class,
            () -> invoke(channel, operation, new AMQP.BasicProperties())));
    assertExpectedEntryFailure("getConnection");
    assertEquals(0, CallDepthThreadLocalMap.getCallDepth(Channel.class));

    channel.connection = () -> connection(null);
    invoke(channel, operation, new AMQP.BasicProperties());
    assertEquals(0, CallDepthThreadLocalMap.getCallDepth(Channel.class));
    assertTraces(trace(span().root().type("queue").resourceName(resourceName(operation))));
  }

  @TableTest({
    "outer   | inner  ",
    "command | command",
    "command | publish",
    "command | get    ",
    "publish | command",
    "publish | publish",
    "publish | get    ",
    "get     | command",
    "get     | publish",
    "get     | get    "
  })
  void nestedCallsPreserveOuterDepth(String outer, String inner) throws Exception {
    TestChannel channel = newChannel(null);
    channel.onCall =
        () -> {
          assertEquals(1, CallDepthThreadLocalMap.getCallDepth(Channel.class));
          try {
            invoke(channel, inner, new AMQP.BasicProperties());
          } catch (IOException e) {
            throw new AssertionError(e);
          }
          assertEquals(1, CallDepthThreadLocalMap.getCallDepth(Channel.class));
        };

    invoke(channel, outer, new AMQP.BasicProperties());

    assertEquals(2, channel.calls);
    assertEquals(0, CallDepthThreadLocalMap.getCallDepth(Channel.class));
    assertTraces(trace(span().root().type("queue").resourceName(resourceName(outer))));
  }

  @TableTest({
    "operation",
    "command  ",
    "publish  ",
    "get      "
  })
  void getConnectionGetterPreservesOuterDepth(String operation) throws Exception {
    TestChannel channel = newChannel(null);
    channel.connection =
        () -> {
          assertEquals(1, CallDepthThreadLocalMap.getCallDepth(Channel.class));
          try {
            invoke(channel, operation, new AMQP.BasicProperties());
          } catch (IOException e) {
            throw new AssertionError(e);
          }
          assertEquals(1, CallDepthThreadLocalMap.getCallDepth(Channel.class));
          return connection(null);
        };

    channel.basicGet("queue", true);

    assertEquals(2, channel.calls);
    assertEquals(0, CallDepthThreadLocalMap.getCallDepth(Channel.class));
    assertTraces(trace(span().root().type("queue").resourceName("basic.get queue")));
  }

  @Test
  void getExitFailureDoesNotSuppressLaterSpans() throws Exception {
    TestChannel channel = newChannel("getConnection");

    channel.basicGet("queue", true);
    assertExpectedEntryFailure("getConnection");
    assertEquals(1, channel.calls);
    assertEquals(0, CallDepthThreadLocalMap.getCallDepth(Channel.class));

    channel.connection = () -> connection(null);
    channel.basicGet("queue", true);

    assertEquals(2, channel.calls);
    assertEquals(0, CallDepthThreadLocalMap.getCallDepth(Channel.class));
    assertTraces(trace(span().root().type("queue").resourceName("basic.get queue")));
  }

  @TableTest({
    "outerDepth",
    "0         ",
    "1         "
  })
  void placeholderCloseFailurePreservesOuterDepth(int outerDepth) {
    for (int i = 0; i <= outerDepth; i++) {
      CallDepthThreadLocalMap.incrementCallDepth(Channel.class);
    }
    AssertionError failure = new AssertionError("Scope close failed");
    Object placeholderScope =
        new ContextScope() {
          @Override
          public Context context() {
            return Context.root();
          }

          @Override
          public void close() {
            throw failure;
          }
        };

    assertSame(
        failure,
        assertThrows(
            AssertionError.class,
            () ->
                RabbitChannelInstrumentation.ChannelGetAdvice.extractAndStartSpan(
                    null, "queue", 0, (ContextScope) placeholderScope, outerDepth, null, null)));
    assertEquals(outerDepth, CallDepthThreadLocalMap.getCallDepth(Channel.class));
  }

  private static TestChannel newChannel(String failingGetter) throws Exception {
    TestChannel channel =
        new ByteBuddy()
            .subclass(TestChannel.class)
            .method(isAbstract())
            .intercept(StubMethod.INSTANCE)
            .make()
            .load(TestChannel.class.getClassLoader())
            .getLoaded()
            .getDeclaredConstructor()
            .newInstance();
    channel.connection =
        () -> {
          if ("getConnection".equals(failingGetter)) {
            throw new IllegalStateException("getConnection failed");
          }
          return connection(failingGetter);
        };
    return channel;
  }

  private static void assertExpectedEntryFailure(String failingGetter) {
    String errors = InstrumentationErrors.describeErrors();
    assertTrue(errors.startsWith("1 instrumentation errors"), errors);
    assertTrue(errors.contains("IllegalStateException: " + failingGetter + " failed"), errors);
    InstrumentationErrors.resetErrors();
  }

  private static Connection connection(String failingGetter) {
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              if (method.getName().equals(failingGetter)) {
                throw new IllegalStateException(failingGetter + " failed");
              }
              switch (method.getName()) {
                case "getPort":
                  return 5672;
                case "getAddress":
                  return InetAddress.getLoopbackAddress();
                default:
                  return null;
              }
            });
  }

  private static void invoke(TestChannel channel, String operation, AMQP.BasicProperties properties)
      throws IOException {
    if (operation.equals("publish")) {
      channel.basicPublish("exchange", "route", false, false, properties, new byte[0]);
    } else if (operation.equals("get")) {
      channel.basicGet("queue", true);
    } else {
      channel.queueDeclare();
    }
  }

  private static String resourceName(String operation) {
    switch (operation) {
      case "publish":
        return "basic.publish exchange -> route";
      case "get":
        return "basic.get queue";
      default:
        return "Channel.queueDeclare";
    }
  }
}
