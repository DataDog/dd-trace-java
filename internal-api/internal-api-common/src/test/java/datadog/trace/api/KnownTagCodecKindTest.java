package datadog.trace.api;

import static datadog.trace.api.KnownTagCodec.DIRECTION_OUTBOUND;
import static datadog.trace.api.KnownTagCodec.DIRECTION_UNKNOWN;
import static datadog.trace.api.KnownTagCodec.KIND_BROKER;
import static datadog.trace.api.KnownTagCodec.KIND_CLIENT;
import static datadog.trace.api.KnownTagCodec.KIND_CONSUMER;
import static datadog.trace.api.KnownTagCodec.KIND_CUSTOM;
import static datadog.trace.api.KnownTagCodec.KIND_INTERNAL;
import static datadog.trace.api.KnownTagCodec.KIND_PRODUCER;
import static datadog.trace.api.KnownTagCodec.KIND_SERVER;
import static datadog.trace.api.KnownTagCodec.KIND_UNSET;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

/** The span-kind and direction helpers that resolve a concept's shared name. */
class KnownTagCodecKindTest {
  @TableTest({
    "kind     | number | direction",
    "server   | 1      | 0        ",
    "client   | 2      | 1        ",
    "producer | 3      | 1        ",
    "consumer | 4      | 0        ",
    "internal | 5      | 2        ",
    "broker   | 6      | -1       ",
    "custom   | 7      | -1       "
  })
  void aKindHasANumberAndADirection(String kind, int number, int direction) {
    assertEquals(number, KnownTagCodec.kindOf(kind));
    assertEquals(direction, KnownTagCodec.directionOfKind(kind));
  }

  @Test
  void noKindHasNoNumberOrDirection() {
    assertEquals(KIND_UNSET, KnownTagCodec.kindOf(null));
    assertEquals(DIRECTION_UNKNOWN, KnownTagCodec.directionOfKind(null));
    assertEquals(DIRECTION_UNKNOWN, KnownTagCodec.directionOf(TagMap.create()));
  }

  @Test
  void aSpansDirectionComesFromItsKind() {
    TagMap tags = TagMap.create();
    tags.set("span.kind", "client");
    assertEquals(DIRECTION_OUTBOUND, KnownTagCodec.directionOf(tags));
  }

  @Test
  void onlyServerClientProducerAndConsumerSpansResolveASharedNameOnWrite() {
    for (int kind : new int[] {KIND_SERVER, KIND_CLIENT, KIND_PRODUCER, KIND_CONSUMER}) {
      assertTrue(KnownTagCodec.datadogWriteIdOf("peer.port", kind) != 0, "kind " + kind);
    }
    for (int kind : new int[] {KIND_UNSET, KIND_INTERNAL, KIND_BROKER, KIND_CUSTOM}) {
      assertEquals(0L, KnownTagCodec.datadogWriteIdOf("peer.port", kind), "kind " + kind);
    }
  }

  @Test
  void aConceptsOpenTelemetryNameIsKindScoped() {
    assertTrue(KnownTagCodec.isKindScoped("server.port"));
    assertTrue(KnownTagCodec.isKindScoped("client.port"));
    assertFalse(KnownTagCodec.isKindScoped("http.request.method"));
    assertFalse(KnownTagCodec.isKindScoped("my.custom.tag"));
    assertFalse(KnownTagCodec.isKindScoped(null));
  }

  @Test
  void aNullNameResolvesToNothing() {
    assertEquals(0L, KnownTagCodec.datadogIdOf(null, KIND_CLIENT));
    assertEquals(0L, KnownTagCodec.datadogWriteIdOf(null, KIND_CLIENT));
    assertEquals(0L, KnownTagCodec.openTelemetryIdOf(null, KIND_CLIENT));
    assertEquals(0L, KnownTagCodec.directionalIdOf(null, DIRECTION_OUTBOUND));
    assertEquals(0, KnownTagCodec.conceptsNamed(null).length);
    assertFalse(KnownTagCodec.isDirectionScoped(null));
  }

  @Test
  void aDirectionScopedNameIsRecognized() {
    assertTrue(KnownTagCodec.isDirectionScoped("server.address"));
    assertFalse(KnownTagCodec.isDirectionScoped("my.custom.tag"));
  }
}
