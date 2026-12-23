package datadog.trace.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class TagMapLedgerSpanKindTest {
  @Test
  void noSpanKind() {
    assertNull(TagMap.ledger().set("a", "b").finalSpanKind());
  }

  @Test
  void theLastSpanKindWins() {
    TagMap.Ledger ledger =
        TagMap.ledger()
            .set("span.kind", "server")
            .set("peer.port", 8080)
            .set("span.kind", "client")
            .set("a", "b");
    assertEquals("client", ledger.finalSpanKind());
  }

  @Test
  void aLaterRemovalClearsIt() {
    TagMap.Ledger ledger = TagMap.ledger().set("span.kind", "server").remove("span.kind");
    assertNull(ledger.finalSpanKind());
  }

  @Test
  void aSetAfterARemovalCounts() {
    TagMap.Ledger ledger =
        TagMap.ledger().set("span.kind", "server").remove("span.kind").set("span.kind", "consumer");
    assertEquals("consumer", ledger.finalSpanKind());
  }

  @Test
  void resetForgetsIt() {
    TagMap.Ledger ledger = TagMap.ledger().set("span.kind", "server");
    ledger.reset();
    assertNull(ledger.finalSpanKind());
  }

  @Test
  void growingTheLedgerKeepsIt() {
    TagMap.Ledger ledger = TagMap.ledger(1).set("span.kind", "producer");
    for (int i = 0; i < 20; i++) {
      ledger.set("tag" + i, i);
    }
    assertEquals("producer", ledger.finalSpanKind());
  }
}
