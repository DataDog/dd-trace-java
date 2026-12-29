package testdog.trace.instrumentation.rabbitmq.amqp;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static java.util.Arrays.asList;
import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.impl.AMQCommand;
import com.rabbitmq.client.impl.AMQImpl;
import com.rabbitmq.client.impl.ChannelN;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.DDSpan;
import datadog.trace.instrumentation.rabbitmq.amqp.RabbitChannelInstrumentation;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.util.HashSet;
import java.util.Set;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.StubMethod;
import net.bytebuddy.matcher.ElementMatcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class RabbitChannelInstrumentationForkedTest extends AbstractInstrumentationTest {
  private ElementMatcher<? super MethodDescription> commandMatcher;

  @BeforeEach
  void findCommandMatcher() {
    new RabbitChannelInstrumentation()
        .methodAdvice((matcher, advice, additional) -> {
          if (advice.endsWith("$ChannelMethodAdvice")) {
            commandMatcher = matcher;
          }
        });
    assertNotNull(commandMatcher);
  }

  @Test
  void matchesConcreteImplementationsOfChannelOperations() throws Exception {
    Set<String> otherMethods =
        new HashSet<>(
            asList(
                "getChannelNumber",
                "getConnection",
                "close",
                "abort",
                "addReturnListener",
                "removeReturnListener",
                "clearReturnListeners",
                "addFlowListener",
                "removeFlowListener",
                "clearFlowListeners",
                "addConfirmListener",
                "removeConfirmListener",
                "clearConfirmListeners",
                "getDefaultConsumer",
                "setDefaultConsumer",
                "getFlow",
                "getNextPublishSeqNo",
                "addShutdownListener",
                "removeShutdownListener",
                "getCloseReason",
                "notifyListeners",
                "isOpen",
                "basicGet",
                "basicPublish"));
    for (Method apiMethod : Channel.class.getMethods()) {
      Method implementation =
          ChannelN.class.getMethod(apiMethod.getName(), apiMethod.getParameterTypes());
      assertEquals(
          !otherMethods.contains(apiMethod.getName()),
          commandMatcher.matches(new MethodDescription.ForLoadedMethod(implementation)),
          implementation.toString());
    }
  }

  @TableTest({
    "Scenario                        | Name                 ",
    "channel opening                 | open                 ",
    "asynchronous command processing | processAsync         ",
    "shutdown processing             | processShutdownSignal",
    "RPC continuation tracking       | enqueueRpc           ",
    "consumer lookup                 | hasConsumer          ",
    "string representation           | toString             "
  })
  void ignoresClientInternals(String name) {
    for (Method method : ChannelN.class.getMethods()) {
      if (method.getName().equals(name)) {
        assertFalse(
            commandMatcher.matches(new MethodDescription.ForLoadedMethod(method)),
            method.toString());
      }
    }
  }

  @Test
  void tracesOverridesWithoutCheckedExceptionsAndNestedOverloadsOnce() throws Exception {
    TestChannel channel = newChannel();
    AgentSpan parent = startSpan("test", "parent");
    try (ContextScope ignored = activateSpan(parent)) {
      channel.basicQos(10);
      assertSame(parent, activeSpan());
      channel.basicQos(20);
      assertSame(parent, activeSpan());
    } finally {
      parent.finish();
    }
    writer.waitForTraces(1);
    assertEquals(1, writer.size());
    assertEquals(3, writer.firstTrace().size());
    for (DDSpan span : writer.firstTrace()) {
      if (span.getSpanId() != parent.getSpanId()) {
        assertEquals(parent.getSpanId(), span.getParentId());
        assertEquals("basic.qos", span.getResourceName().toString());
        assertFalse(span.isError());
      }
    }
  }

  @Test
  void tracesNarrowedExceptionsAndResetsCallDepthAfterFailure() throws Exception {
    TestChannel channel = newChannel();
    assertThrows(FileNotFoundException.class, () -> channel.queuePurge("missing"));
    channel.basicQos(10);
    writer.waitForTraces(2);
    assertEquals(2, writer.size());
    DDSpan failed = writer.get(0).get(0);
    assertEquals("queue.purge", failed.getResourceName().toString());
    assertEquals(FileNotFoundException.class.getName(), failed.getTag("error.type"));
    assertEquals("basic.qos", writer.get(1).get(0).getResourceName().toString());
  }

  @Test
  void ignoresUnrelatedMethodsEvenWhenTheyDeclareIOException() throws Exception {
    TestChannel channel = newChannel();
    channel.unrelatedOperation();
    assertEquals(0, writer.size());
  }

  private static TestChannel newChannel() throws Exception {
    // Implement unused Channel methods without coupling this fixture to one client API version.
    TestChannel channel =
        new ByteBuddy()
            .subclass(TestChannel.class)
            .method(isAbstract())
            .intercept(StubMethod.INSTANCE)
            .make()
            .load(TestChannel.class.getClassLoader(), ClassLoadingStrategy.Default.WRAPPER)
            .getLoaded()
            .getDeclaredConstructor()
            .newInstance();
    channel.connection =
        (Connection)
            Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, arguments) -> {
                  switch (method.getName()) {
                    case "getAddress":
                      return InetAddress.getLoopbackAddress();
                    case "getPort":
                      return 5672;
                    default:
                      throw new UnsupportedOperationException(method.toString());
                  }
                });
    return channel;
  }

  public abstract static class TestChannel implements Channel {
    private Connection connection;

    @Override
    public Connection getConnection() {
      return connection;
    }

    @Override
    public void basicQos(int prefetch) {
      AgentSpan outer = activeSpan();
      assertNotNull(outer);
      basicQos(0, prefetch, false);
      assertSame(outer, activeSpan());
    }

    @Override
    public void basicQos(int size, int count, boolean global) {
      new AMQCommand(new AMQImpl.Basic.Qos(size, count, global));
    }

    @Override
    public AMQImpl.Queue.PurgeOk queuePurge(String queue) throws FileNotFoundException {
      new AMQCommand(new AMQImpl.Queue.Purge(0, queue, false));
      throw new FileNotFoundException(queue);
    }

    public void unrelatedOperation() throws IOException {
      assertNull(activeSpan());
    }
  }
}
