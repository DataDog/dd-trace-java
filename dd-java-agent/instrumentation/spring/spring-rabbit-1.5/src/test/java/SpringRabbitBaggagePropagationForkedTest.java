import static datadog.trace.api.config.TraceInstrumentationConfig.LEGACY_CONTEXT_MANAGER_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.PollingConditions;
import java.time.Duration;
import java.util.Collection;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageListener;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.tabletest.junit.TableTest;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

@WithConfig(key = TRACE_PROPAGATION_STYLE, value = "tracecontext,baggage")
abstract class SpringRabbitBaggagePropagationTest extends AbstractInstrumentationTest {
  private static final int ASYNC_TIMEOUT_SECONDS = 15;
  private static final String USER_KEY = "user.id";
  private static final String BAGGAGE_HEADER = "baggage";
  private static final String VALUE = "abc 123,+/%é";
  private static final String HEADER = USER_KEY + "=abc%20123%2C+/%25%C3%A9";
  private static RabbitMQContainer broker;

  @BeforeAll
  static void startBroker() {
    broker =
        new RabbitMQContainer(
            DockerImageName.parse(System.getProperty("test.rabbitmq.image"))
                .asCompatibleSubstituteFor("rabbitmq"));
    broker.withStartupTimeout(Duration.ofSeconds(120));
    broker.start();
  }

  @AfterAll
  static void stopBroker() {
    if (broker != null) {
      broker.stop();
    }
  }

  @TableTest({
    "Scenario             | withParent | fail ",
    "baggage context      | false      | false",
    "baggage with failure | false      | true ",
    "trace and baggage    | true       | false",
    "trace with failure   | true       | true "
  })
  void listenerKeepsBaggageFromDeliveryContinuation(boolean withParent, boolean fail)
      throws Exception {
    CachingConnectionFactory connection =
        new CachingConnectionFactory(broker.getHost(), broker.getMappedPort(5672));
    SimpleMessageListenerContainer listener = new SimpleMessageListenerContainer(connection);
    try {
      String inbound = "baggage-in-" + UUID.randomUUID();
      String outbound = "baggage-out-" + UUID.randomUUID();
      RabbitAdmin admin = new RabbitAdmin(connection);
      admin.declareQueue(new Queue(inbound, false, false, true));
      admin.declareQueue(new Queue(outbound, false, false, true));
      RabbitTemplate template = new RabbitTemplate(connection);
      CompletableFuture<String> handled = new CompletableFuture<>();
      listener.setQueueNames(inbound);
      listener.setDefaultRequeueRejected(false);
      listener.setMessageListener(
          (MessageListener)
              message -> {
                try {
                  assertEquals(VALUE, currentUser());
                  AgentSpan span = AgentSpan.current();
                  assertNotNull(span);
                  assertEquals("amqp.consume", span.getOperationName().toString());
                  template.send(outbound, new Message(message.getBody(), new MessageProperties()));
                  assertSame(span, AgentSpan.current());
                  handled.complete(currentUser());
                } catch (Throwable failure) {
                  handled.completeExceptionally(failure);
                  throw new IllegalStateException("listener assertion failed", failure);
                }
                if (fail) {
                  throw new IllegalStateException("handler failure");
                }
              });
      listener.afterPropertiesSet();
      listener.start();
      Baggage baggage = Baggage.create(singletonMap(USER_KEY, VALUE));
      AgentSpan parent = withParent ? AgentTracer.startSpan("test", "parent") : null;
      try (ContextScope ignored = Context.root().with(baggage).with(parent).attach()) {
        template.send(inbound, new Message("hello".getBytes(UTF_8), new MessageProperties()));
        assertSame(baggage, Baggage.fromContext(Context.current()));
      } finally {
        if (parent != null) {
          parent.finish();
        }
      }
      assertEquals(VALUE, handled.get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
      AtomicReference<Message> received = new AtomicReference<>();
      new PollingConditions(ASYNC_TIMEOUT_SECONDS)
          .delay(0)
          .eventually(() -> {
            received.set(template.receive(outbound));
            assertNotNull(received.get());
          });
      assertEquals(
          HEADER,
          received.get().getMessageProperties().getHeaders().get(BAGGAGE_HEADER).toString());
      new PollingConditions(ASYNC_TIMEOUT_SECONDS)
          .delay(0)
          .eventually(() -> {
            assertEquals(
                1L,
                writer.stream()
                    .flatMap(Collection::stream)
                    .filter(
                        span -> span.getResourceName().toString().equals("amqp.consume " + inbound))
                    .filter(span -> span.isError() == fail)
                    .count());
          });
      assertNull(currentUser());
    } finally {
      listener.stop();
      listener.destroy();
      connection.destroy();
    }
  }

  private static String currentUser() {
    Baggage baggage = Baggage.fromContext(Context.current());
    return baggage == null ? null : baggage.asMap().get(USER_KEY);
  }
}

class SpringRabbitBaggagePropagationForkedTest extends SpringRabbitBaggagePropagationTest {}

@WithConfig(key = LEGACY_CONTEXT_MANAGER_ENABLED, value = "false")
class SpringRabbitBaggageSwapForkedTest extends SpringRabbitBaggagePropagationTest {}
