package datadog.trace.instrumentation.redisson30;

import static datadog.trace.agent.test.utils.TraceUtils.runUnderTrace;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.redis.testcontainers.RedisContainer;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.core.DDSpan;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

class PingSuppressionTest extends AbstractInstrumentationTest {
  private static final Pattern PING_CALLS = Pattern.compile("cmdstat_ping:calls=(\\d+)");

  private static RedisContainer redis;

  @BeforeAll
  static void startRedis() {
    redis =
        new RedisContainer(DockerImageName.parse(System.getProperty("test.redis.image")))
            .waitingFor(Wait.forListeningPort());
    redis.start();
  }

  @AfterAll
  static void stopRedis() {
    redis.stop();
  }

  /** Long enough that connection setup, and its traced PING, finish before the first keepalive. */
  private static final int KEEPALIVE_INTERVAL_MS = 1000;

  @Test
  void keepalivePingCreatesNoSpans() throws Exception {
    Config config = new Config();
    config
        .useSingleServer()
        .setAddress(redis.getRedisURI())
        .setConnectionMinimumIdleSize(1)
        .setConnectionPoolSize(1)
        .setSubscriptionConnectionMinimumIdleSize(1)
        .setSubscriptionConnectionPoolSize(1)
        .setPingConnectionInterval(KEEPALIVE_INTERVAL_MS);
    config.setUseScriptCache(false);

    RedissonClient client = Redisson.create(config);
    try {
      // Setting up a connection sends a traced PING, and newer versions finish setup after
      // create() returns: wait for those spans, well inside the first keepalive interval.
      int setupPingSpans = awaitSetupPingSpans();
      assertTrue(setupPingSpans > 0, "setup PING not traced");
      long pingsBefore = serverPingCount();

      runUnderTrace(
          "parent",
          () -> {
            client.getBucket("foo").set("bar");
            return null;
          });

      // Redisson sends a connection's next keepalive only after checking the previous one
      // completed. Two connections pinging, so four more server PINGs mean at least one
      // connection's first keepalive finished on the client, with its span (if any) done.
      awaitServerPings(pingsBefore + 4);
      assertEquals(setupPingSpans, pingSpanCount(), "keepalive PING traced");
    } finally {
      client.shutdown();
    }

    blockUntilTracesMatch(traces -> find("SET") != null);
    assertEquals(find("parent").getSpanId(), find("SET").getParentId());
  }

  /** The setup PING spans, once their count holds for 100 ms. */
  private int awaitSetupPingSpans() throws InterruptedException {
    long deadline = System.currentTimeMillis() + KEEPALIVE_INTERVAL_MS - 200;
    int count = pingSpanCount();
    long stableSince = System.currentTimeMillis();
    while (System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
      int now = pingSpanCount();
      if (now != count) {
        count = now;
        stableSince = System.currentTimeMillis();
      } else if (count > 0 && System.currentTimeMillis() - stableSince >= 100) {
        break;
      }
    }
    return count;
  }

  private static void awaitServerPings(long expected) throws Exception {
    long deadline = System.currentTimeMillis() + 10 * KEEPALIVE_INTERVAL_MS;
    while (serverPingCount() < expected) {
      assertTrue(System.currentTimeMillis() < deadline, "Redisson didn't ping");
      Thread.sleep(50);
    }
  }

  private int pingSpanCount() {
    int count = 0;
    for (DDSpan span : allSpans()) {
      if ("PING".contentEquals(span.getResourceName())) {
        count++;
      }
    }
    return count;
  }

  /** Reads the server's {@code PING} count without a traced client. */
  private static long serverPingCount() throws Exception {
    String info = redis.execInContainer("redis-cli", "info", "commandstats").getStdout();
    Matcher matcher = PING_CALLS.matcher(info);
    return matcher.find() ? Long.parseLong(matcher.group(1)) : 0;
  }

  private DDSpan find(String resource) {
    for (DDSpan span : allSpans()) {
      if (resource.contentEquals(span.getResourceName())) {
        return span;
      }
    }
    return null;
  }

  private List<DDSpan> allSpans() {
    List<DDSpan> spans = new ArrayList<>();
    for (List<DDSpan> trace : writer) {
      spans.addAll(trace);
    }
    return spans;
  }
}
