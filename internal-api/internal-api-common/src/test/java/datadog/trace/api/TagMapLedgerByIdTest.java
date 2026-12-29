package datadog.trace.api;

import static datadog.trace.api.TagMapLedgerTest.assertEntryRawType;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * {@code TagMap.Ledger}'s id-keyed {@code set}, {@code remove} and {@code smartRemove}: an id
 * records the same entry its tag's name does.
 */
class TagMapLedgerByIdTest {
  @Test
  void recordsTheSameEntryAsTheName() {
    TagMap.Ledger byName =
        TagMap.ledger().set(KnownTags.PEER_HOSTNAME_NAME, (Object) "db.internal");
    TagMap.Ledger byId = TagMap.ledger().set(KnownTags.PEER_HOSTNAME, (Object) "db.internal");

    TagMap.Entry nameEntry = byName.findLastEntry(KnownTags.PEER_HOSTNAME_NAME);
    TagMap.Entry idEntry = byId.findLastEntry(KnownTags.PEER_HOSTNAME_NAME);

    assertEquals(nameEntry.tag(), idEntry.tag());
    assertEquals(nameEntry.tagId(), idEntry.tagId());
    assertEquals(KnownTags.PEER_HOSTNAME, idEntry.tagId());
    assertEquals(nameEntry.rawType, idEntry.rawType);
    assertEquals(nameEntry.objectValue(), idEntry.objectValue());
  }

  @Test
  void keepsEachValueType() {
    TagMap.Ledger ledger = TagMap.ledger();
    ledger.set(KnownTags.DD_PROFILING_ENABLED, true);
    ledger.set(KnownTags.HTTP_RESEND_COUNT, 2);
    ledger.set(KnownTags.PEER_PORT, 5432L);
    ledger.set(KnownTags.PARTITION, 1.5F);
    ledger.set(KnownTags.RECORD_QUEUE_TIME_MS, 2.5D);
    ledger.set(KnownTags.COMPONENT, (CharSequence) "okhttp");
    ledger.set(KnownTags.PEER_HOSTNAME, (Object) "db.internal");

    assertEntryRawType(TagMap.Entry.BOOLEAN, ledger, KnownTags.DD_PROFILING_ENABLED_NAME);
    assertEntryRawType(TagMap.Entry.INT, ledger, KnownTags.HTTP_RESEND_COUNT_NAME);
    assertEntryRawType(TagMap.Entry.LONG, ledger, KnownTags.PEER_PORT_NAME);
    assertEntryRawType(TagMap.Entry.FLOAT, ledger, KnownTags.PARTITION_NAME);
    assertEntryRawType(TagMap.Entry.DOUBLE, ledger, KnownTags.RECORD_QUEUE_TIME_MS_NAME);
    assertEntryRawType(TagMap.Entry.OBJECT, ledger, KnownTags.COMPONENT_NAME);
    assertEntryRawType(TagMap.Entry.ANY, ledger, KnownTags.PEER_HOSTNAME_NAME);
  }

  @Test
  void removeByIdRemovesATagSetByName() {
    TagMap.Ledger ledger = TagMap.ledger();
    ledger.set(KnownTags.PEER_HOSTNAME_NAME, "db.internal");
    ledger.remove(KnownTags.PEER_HOSTNAME);

    assertTrue(ledger.containsRemovals());
    assertNull(ledger.build().getString(KnownTags.PEER_HOSTNAME_NAME));
  }

  @Test
  void smartRemoveByIdRemovesARecordedTag() {
    TagMap.Ledger ledger = TagMap.ledger();
    ledger.set(KnownTags.PEER_HOSTNAME, (Object) "db.internal");
    ledger.smartRemove(KnownTags.PEER_HOSTNAME);

    assertTrue(ledger.containsRemovals());
    assertNull(ledger.build().getString(KnownTags.PEER_HOSTNAME_NAME));
  }

  @Test
  void smartRemoveByIdSkipsAnUnrecordedTag() {
    TagMap.Ledger ledger = TagMap.ledger();
    ledger.set(KnownTags.COMPONENT, (Object) "okhttp");
    ledger.smartRemove(KnownTags.PEER_HOSTNAME);

    assertFalse(ledger.containsRemovals());
  }
}
