package com.datadog.profiling.otel.proto.dictionary;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LinkTableTest {

  private LinkTable table;

  @BeforeEach
  void setUp() {
    table = new LinkTable();
  }

  @Test
  void indexZeroIsEmptyLink() {
    LinkTable.LinkEntry entry = table.get(0);
    assertEquals(16, entry.traceId.length);
    assertEquals(8, entry.spanId.length);
    // All zeros
    for (byte b : entry.traceId) {
      assertEquals(0, b);
    }
    for (byte b : entry.spanId) {
      assertEquals(0, b);
    }
    assertEquals(1, table.size());
  }

  @Test
  void internAllZerosReturnsIndexZero() {
    assertEquals(0, table.intern(0L, 0L));
  }

  @Test
  void internReturnsConsistentIndices() {
    int idx1 = table.intern(1L, 2L);
    int idx2 = table.intern(1L, 2L);
    assertEquals(idx1, idx2);
  }

  @Test
  void internDifferentLinksReturnsDifferentIndices() {
    int idx1 = table.intern(1L, 1L);
    int idx2 = table.intern(2L, 2L);
    assertNotEquals(idx1, idx2);
  }

  @Test
  void internFromLongValues() {
    int idx = table.intern(0x123456789ABCDEF0L, 0xFEDCBA9876543210L);
    assertNotEquals(0, idx);

    LinkTable.LinkEntry entry = table.get(idx);
    // Trace ID should have value in lower 64 bits (big-endian)
    assertEquals(0x12, entry.traceId[8] & 0xFF);
    assertEquals(0x34, entry.traceId[9] & 0xFF);
    // Span ID should be big-endian
    assertEquals((byte) 0xFE, entry.spanId[0]);
    assertEquals((byte) 0xDC, entry.spanId[1]);
  }

  @Test
  void resetClearsTable() {
    table.intern(1L, 1L);
    table.intern(2L, 2L);
    assertEquals(3, table.size());

    table.reset();
    assertEquals(1, table.size());
  }
}
