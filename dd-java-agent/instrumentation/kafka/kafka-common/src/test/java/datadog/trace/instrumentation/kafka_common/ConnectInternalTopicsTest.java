package datadog.trace.instrumentation.kafka_common;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ConnectInternalTopicsTest {
  private static final String[] INTERNAL_NAMES = {
    "mm2-offset-syncs.source.internal",
    "mm2-configs.source.internal",
    "mm2-offsets.target.internal",
    "mm2-status.target.internal",
    "source.checkpoints.internal"
  };

  @AfterEach
  void reset() {
    ConnectInternalTopics.reset();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "mm2-offset-syncs.source.internal",
        "mm2-configs.source.internal",
        "mm2-offsets.target.internal",
        "mm2-status.target.internal",
        "source.checkpoints.internal"
      })
  void skipsMirrorMakerNamesInAConnectWorker(String topic) {
    ConnectInternalTopics.markConnectWorker();

    assertTrue(ConnectInternalTopics.isInternal(topic));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "orders",
        "connect-offsets",
        "_connect-offsets",
        "_connectors_audit",
        "orders.internal",
        "mm2-orders",
        "heartbeats",
        "source.heartbeats",
        "devices.heartbeats",
        "source.orders"
      })
  void keepsApplicationTopicsInAConnectWorker(String topic) {
    ConnectInternalTopics.markConnectWorker();

    assertFalse(ConnectInternalTopics.isInternal(topic));
  }

  @Test
  void skipsRegisteredTopics() {
    ConnectInternalTopics.register("connect-offsets");
    ConnectInternalTopics.register("connect-configs");
    ConnectInternalTopics.register("connect-status");
    ConnectInternalTopics.register("orders-connector-offsets");

    assertTrue(ConnectInternalTopics.isInternal("connect-offsets"));
    assertTrue(ConnectInternalTopics.isInternal("connect-configs"));
    assertTrue(ConnectInternalTopics.isInternal("connect-status"));
    assertTrue(ConnectInternalTopics.isInternal("orders-connector-offsets"));
    assertFalse(ConnectInternalTopics.isInternal("orders"));
  }

  @Test
  void ignoresEmptyRegisteredTopics() {
    ConnectInternalTopics.register(null);
    ConnectInternalTopics.register("");

    assertFalse(ConnectInternalTopics.isInternal(""));
    assertFalse(ConnectInternalTopics.isInternal(null));
  }

  @Test
  void keepsEveryTopicOutsideAConnectWorker() {
    for (String topic : INTERNAL_NAMES) {
      assertFalse(ConnectInternalTopics.isInternal(topic), topic);
    }
  }
}
