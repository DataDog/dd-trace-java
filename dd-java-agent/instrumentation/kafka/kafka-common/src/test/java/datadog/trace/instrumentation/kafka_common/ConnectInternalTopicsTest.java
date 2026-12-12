package datadog.trace.instrumentation.kafka_common;

import static datadog.trace.instrumentation.kafka_common.ConnectInternalTopics.isInternal;
import static datadog.trace.instrumentation.kafka_common.ConnectInternalTopics.markConnectWorker;
import static datadog.trace.instrumentation.kafka_common.ConnectInternalTopics.register;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class ConnectInternalTopicsTest {

  static Stream<String> mirrorMakerInternalNames() {
    return Stream.of(
        "mm2-offset-syncs.source.internal",
        "mm2-configs.source.internal",
        "mm2-offsets.target.internal",
        "mm2-status.target.internal",
        "source.checkpoints.internal");
  }

  @AfterEach
  void reset() {
    ConnectInternalTopics.reset();
  }

  @ParameterizedTest
  @MethodSource("mirrorMakerInternalNames")
  void skipsMirrorMakerNamesInAConnectWorker(String topic) {
    markConnectWorker();

    assertTrue(isInternal(topic));
  }

  @ParameterizedTest
  @MethodSource("mirrorMakerInternalNames")
  void keepsMirrorMakerNamesOutsideAConnectWorker(String topic) {
    assertFalse(isInternal(topic));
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
    markConnectWorker();

    assertFalse(isInternal(topic));
  }

  @Test
  void skipsRegisteredTopics() {
    register("connect-offsets");
    register("connect-configs");
    register("connect-status");
    register("orders-connector-offsets");

    assertTrue(isInternal("connect-offsets"));
    assertTrue(isInternal("connect-configs"));
    assertTrue(isInternal("connect-status"));
    assertTrue(isInternal("orders-connector-offsets"));
    assertFalse(isInternal("orders"));
  }

  @Test
  void ignoresEmptyRegisteredTopics() {
    register(null);
    register("");

    assertFalse(isInternal(""));
    assertFalse(isInternal(null));
  }
}
