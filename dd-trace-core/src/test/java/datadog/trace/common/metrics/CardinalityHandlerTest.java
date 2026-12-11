package datadog.trace.common.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import java.nio.CharBuffer;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class CardinalityHandlerTest {
  /**
   * A CharSequence that doesn't hash by content is still found after the table grows, and matches a
   * stored value of the same content.
   */
  @Test
  void aCharSequenceIsFoundByContentAfterTheTableGrows() {
    PropertyCardinalityHandler handler = new PropertyCardinalityHandler("resource", 5);
    CharBuffer buffer = CharBuffer.wrap("a");
    UTF8BytesString first = handler.register(buffer);
    for (String value : new String[] {"b", "c", "d", "e"}) {
      // the fifth value grows the table past its first 8 slots
      handler.register(value);
    }

    assertSame(first, handler.register(buffer), "found again, not blocked or counted twice");
    assertSame(first, handler.register(new StringBuilder("a")));
    assertSame(first, handler.register("a"));
  }

  @Test
  void propertyReturnsSameInstanceForRepeatedValueUntilLimit() {
    PropertyCardinalityHandler h = new PropertyCardinalityHandler("test", 3);
    UTF8BytesString a1 = h.register("a");
    UTF8BytesString a2 = h.register("a");
    assertSame(a1, a2);
    assertEquals("a", a1.toString());
  }

  @Test
  void propertyOverLimitReturnsBlockedSentinel() {
    PropertyCardinalityHandler h = new PropertyCardinalityHandler("test", 2);
    UTF8BytesString a = h.register("a");
    UTF8BytesString b = h.register("b");
    UTF8BytesString blocked1 = h.register("c");
    UTF8BytesString blocked2 = h.register("d");

    assertEquals("tracer_blocked_value", blocked1.toString());
    // same sentinel for all overflow values
    assertSame(blocked1, blocked2);
    assertNotSame(blocked1, a);
    assertNotSame(blocked1, b);
  }

  @Test
  void propertyResetRefreshesBudget() {
    PropertyCardinalityHandler h = new PropertyCardinalityHandler("test", 2);
    h.register("a");
    h.register("b");
    UTF8BytesString blocked = h.register("c");
    assertEquals("tracer_blocked_value", blocked.toString());

    h.reset();
    // After reset, three distinct values fit again. Prior-cycle instances are reused
    // (see propertyPriorCycleInstancesAreReusedAcrossReset for the dedicated check); here
    // we just confirm that the budget refreshed so values previously blocked now have
    // a slot.
    UTF8BytesString afterReset = h.register("a");
    assertEquals("a", afterReset.toString());
    UTF8BytesString c = h.register("c");
    assertEquals("c", c.toString());
    UTF8BytesString blockedAgain = h.register("d");
    UTF8BytesString blockedYetAgain = h.register("e");
    assertEquals("tracer_blocked_value", blockedAgain.toString());
    assertSame(blockedAgain, blockedYetAgain);
  }

  @Test
  void propertyPriorCycleInstancesAreReusedAcrossReset() {
    // Dual role: the handler is also a UTF8 cache. Values held in the prior cycle are
    // reused on the first registration in the new cycle, so aggregate entries that hold a
    // reference to a UTF8BytesString still match on identity after the per-cycle reset.
    // This is the cache-survives-reset property the canonical-key lookup depends on.
    PropertyCardinalityHandler h = new PropertyCardinalityHandler("test", 4);
    UTF8BytesString aBefore = h.register("a");
    UTF8BytesString bBefore = h.register("b");

    h.reset();

    assertSame(aBefore, h.register("a"));
    assertSame(bBefore, h.register("b"));
    // Same-cycle subsequent registration continues to return the reused instance.
    assertSame(aBefore, h.register("a"));
  }

  @Test
  void propertyPriorCycleReuseSurvivesOneResetButNotTwo() {
    // Reuse window is one cycle deep -- the handler swaps current/prior on reset, so a
    // value last seen two cycles ago is no longer cached and will be re-allocated.
    PropertyCardinalityHandler h = new PropertyCardinalityHandler("test", 4);
    UTF8BytesString first = h.register("a");

    h.reset();
    h.reset();

    UTF8BytesString afterTwoResets = h.register("a");
    assertNotSame(first, afterTwoResets);
    assertEquals("a", afterTwoResets.toString());
  }

  @Test
  void tagPrefixesValuesAndReusesUnderLimit() {
    TagCardinalityHandler h = new TagCardinalityHandler("peer.hostname", 4);
    UTF8BytesString first = h.register("host-a");
    UTF8BytesString second = h.register("host-a");
    UTF8BytesString other = h.register("host-b");

    assertSame(first, second);
    assertNotSame(first, other);
    assertEquals("peer.hostname:host-a", first.toString());
    assertEquals("peer.hostname:host-b", other.toString());
  }

  @Test
  void tagOverLimitReturnsTaggedSentinel() {
    TagCardinalityHandler h = new TagCardinalityHandler("peer.service", 1);
    h.register("svc-1");
    UTF8BytesString blocked = h.register("svc-2");
    assertEquals("peer.service:tracer_blocked_value", blocked.toString());
  }

  @Test
  void tagResetRefreshesBudgetAndSentinelStaysStable() {
    TagCardinalityHandler h = new TagCardinalityHandler("x", 1);
    h.register("v1");
    UTF8BytesString blockedBefore = h.register("v2");
    h.reset();
    h.register("v1");
    UTF8BytesString blockedAfter = h.register("v2");
    // Both are the same sentinel instance (cacheBlocked is not cleared on reset).
    assertSame(blockedBefore, blockedAfter);
  }

  @Test
  void tagPriorCycleInstancesAreReusedAcrossReset() {
    // Mirrors propertyPriorCycleInstancesAreReusedAcrossReset: the pre-built "tag:value"
    // UTF8BytesString from the prior cycle is reused on the first registration in the new
    // cycle -- no re-concatenation, no re-encoding.
    TagCardinalityHandler h = new TagCardinalityHandler("peer.hostname", 4);
    UTF8BytesString hostABefore = h.register("host-a");
    UTF8BytesString hostBBefore = h.register("host-b");

    h.reset();

    assertSame(hostABefore, h.register("host-a"));
    assertSame(hostBBefore, h.register("host-b"));
  }

  @Test
  void tagValueAtLengthCapPassesAndOverCapCollapses() {
    // Length cap is enforced independently of the cardinality budget: give a generous budget (10)
    // so only the length branch can block. A value of exactly maxValueLength passes; one character
    // longer collapses to the blocked sentinel. The 200-char cap here is the shipped
    // MetricCardinalityLimits.ADDITIONAL_TAG_MAX_VALUE_LENGTH.
    TagCardinalityHandler h = new TagCardinalityHandler("k", 10, true, 200);
    String atCap = stringOfLength(200);
    String overCap = stringOfLength(201);

    assertEquals("k:" + atCap, h.register(atCap).toString());
    assertEquals("k:tracer_blocked_value", h.register(overCap).toString());
    // The over-cap value is a length ("oversized") collapse, tracked separately from the
    // cardinality-collapse count that reset() returns.
    assertEquals(1, h.oversizedCount());
    assertEquals(0, h.reset());
  }

  @Test
  void tagValueLengthCapNotEnforcedWhenSentinelDisabled() {
    // With the blocked sentinel disabled the length branch is skipped: an oversized value flows
    // through verbatim (limits-disabled mode never masks values).
    TagCardinalityHandler h = new TagCardinalityHandler("k", 10, false, 200);
    String overCap = stringOfLength(201);
    assertEquals("k:" + overCap, h.register(overCap).toString());
    assertEquals(0, h.oversizedCount());
    assertEquals(0, h.reset());
  }

  @Test
  void propertyRegisterOfNullReturnsEmpty() {
    PropertyCardinalityHandler h = new PropertyCardinalityHandler("test", 4);
    // Null input short-circuits to UTF8BytesString.EMPTY -- the universal "absent" sentinel that
    // AggregateEntry's optional UTF8 fields use in place of null.
    assertSame(UTF8BytesString.EMPTY, h.register(null));
  }

  @Test
  void propertyRegisterOfNullDoesNotConsumeBudget() {
    PropertyCardinalityHandler h = new PropertyCardinalityHandler("test", 2);
    h.register(null);
    h.register(null);
    h.register(null);
    // Three null registrations didn't consume the budget; two real values still fit.
    assertEquals("a", h.register("a").toString());
    assertEquals("b", h.register("b").toString());
    // Third real value spills to the blocked sentinel (limit = 2).
    assertEquals("tracer_blocked_value", h.register("c").toString());
  }

  @Test
  void tagRegisterOfNullReturnsEmpty() {
    TagCardinalityHandler h = new TagCardinalityHandler("peer.hostname", 4);
    // Null returns EMPTY (no "tag:" prefix applied -- the sentinel is the same EMPTY singleton
    // every handler returns for null input).
    assertSame(UTF8BytesString.EMPTY, h.register(null));
  }

  @Test
  void tagRegisterOfNullDoesNotConsumeBudget() {
    TagCardinalityHandler h = new TagCardinalityHandler("peer.hostname", 2);
    h.register(null);
    h.register(null);
    h.register(null);
    // Three null registrations didn't consume the budget; two real values still fit.
    assertEquals("peer.hostname:a", h.register("a").toString());
    assertEquals("peer.hostname:b", h.register("b").toString());
    // Third real value spills to the blocked sentinel (limit = 2).
    assertEquals("peer.hostname:tracer_blocked_value", h.register("c").toString());
  }

  @Test
  void propertyResetReturnsBlockedCount() {
    PropertyCardinalityHandler h = new PropertyCardinalityHandler("test", 1);
    // within limit
    h.register("a");
    // blocked
    h.register("b");
    // blocked
    h.register("c");
    assertEquals(2, h.reset());
    // no blocks in the empty new cycle
    assertEquals(0, h.reset());
  }

  @Test
  void tagResetReturnsBlockedCount() {
    TagCardinalityHandler h = new TagCardinalityHandler("peer.hostname", 1);
    // within limit
    h.register("a");
    // blocked
    h.register("b");
    // blocked
    h.register("c");
    assertEquals(2, h.reset());
    // no blocks in the empty new cycle
    assertEquals(0, h.reset());
  }

  // ---- limits-disabled mode (Config flag off): cache size still capped, but over-cap values
  // get freshly-allocated UTF8 rather than the blocked sentinel.
  @Test
  void propertyOverLimitWithSentinelDisabledReturnsFreshUtf8() {
    PropertyCardinalityHandler h = new PropertyCardinalityHandler("test", 2, false);
    UTF8BytesString a = h.register("a");
    UTF8BytesString b = h.register("b");
    UTF8BytesString c = h.register("c");
    UTF8BytesString d = h.register("d");
    // Real values (not the "tracer_blocked_value" sentinel) so the wire format carries them.
    assertEquals("c", c.toString());
    assertEquals("d", d.toString());
    // The first two stay cached and identity-stable.
    assertSame(a, h.register("a"));
    assertSame(b, h.register("b"));
    // Over-cap values are NOT cached -- a second call allocates a fresh instance.
    assertNotSame(c, h.register("c"));
    assertEquals("c", h.register("c").toString());
  }

  @Test
  void propertyOverLimitWithSentinelDisabledReusesPriorCycleInstances() {
    // Prior-cycle reuse runs in disabled mode too: a value that was seen last cycle but is now
    // over-budget still gets its prior-cycle UTF8BytesString back instead of an allocation.
    PropertyCardinalityHandler h = new PropertyCardinalityHandler("test", 2, false);
    UTF8BytesString cBeforeReset = h.register("c");

    h.reset();
    // Fill the budget with two different values so "c" lands over-cap.
    h.register("x");
    h.register("y");
    UTF8BytesString cAfterReset = h.register("c");
    assertSame(cBeforeReset, cAfterReset);
  }

  @Test
  void tagOverLimitWithSentinelDisabledReturnsFreshUtf8() {
    TagCardinalityHandler h = new TagCardinalityHandler("peer.hostname", 1, false);
    h.register("host-a");
    UTF8BytesString hostB = h.register("host-b");
    UTF8BytesString hostC = h.register("host-c");

    assertEquals("peer.hostname:host-b", hostB.toString());
    assertEquals("peer.hostname:host-c", hostC.toString());
  }

  @Test
  void tagOverLimitWithSentinelDisabledNeverSubstitutesBlockedSentinel() {
    TagCardinalityHandler h = new TagCardinalityHandler("peer.service", 1, false);
    h.register("svc-1");
    UTF8BytesString overCap = h.register("svc-2");
    assertEquals("peer.service:svc-2", overCap.toString());
  }

  private static String stringOfLength(int length) {
    char[] chars = new char[length];
    Arrays.fill(chars, 'x');
    return new String(chars);
  }

  @Test
  void propertyHoldsNoTableUntilItsFirstValue() {
    PropertyCardinalityHandler handler = new PropertyCardinalityHandler("resource", 512);
    assertEquals(0, handler.tableCapacity());
    handler.register("a");
    assertEquals(8, handler.tableCapacity());
  }

  @Test
  void propertyTableGrowsToFitItsValuesAndKeepsThemFindable() {
    PropertyCardinalityHandler handler = new PropertyCardinalityHandler("resource", 512);
    UTF8BytesString[] first = new UTF8BytesString[100];
    for (int i = 0; i < first.length; ++i) {
      first[i] = handler.register("value-" + i);
    }
    assertEquals(256, handler.tableCapacity());
    for (int i = 0; i < first.length; ++i) {
      assertSame(first[i], handler.register("value-" + i));
    }
  }

  @Test
  void propertyTableStopsGrowingAtTheBudget() {
    PropertyCardinalityHandler handler = new PropertyCardinalityHandler("resource", 512);
    for (int i = 0; i < 600; ++i) {
      handler.register("value-" + i);
    }
    assertEquals(1024, handler.tableCapacity());
    assertEquals("tracer_blocked_value", handler.register("one-more").toString());
  }

  @Test
  void propertyResetSizesTheNextTableForTheLastCycle() {
    PropertyCardinalityHandler handler = new PropertyCardinalityHandler("resource", 512);
    for (int i = 0; i < 100; ++i) {
      handler.register("value-" + i);
    }
    handler.reset();
    assertEquals(256, handler.tableCapacity());

    for (int i = 0; i < 3; ++i) {
      handler.register("value-" + i);
    }
    handler.reset();
    assertEquals(8, handler.tableCapacity());
    // a cycle with no values releases the tables
    handler.reset();
    assertEquals(0, handler.tableCapacity());
  }

  @Test
  void propertyPriorCycleReuseWorksAcrossTableSizes() {
    PropertyCardinalityHandler handler = new PropertyCardinalityHandler("resource", 512);
    UTF8BytesString[] first = new UTF8BytesString[100];
    for (int i = 0; i < first.length; ++i) {
      first[i] = handler.register("value-" + i);
    }
    handler.reset();
    for (int i = 0; i < 3; ++i) {
      assertSame(first[i], handler.register("value-" + i));
    }
    // the next table is sized for 3 values, while the prior one still has room for 100
    handler.reset();
    assertEquals(8, handler.tableCapacity());
    assertSame(first[1], handler.register("value-1"));
  }

  @Test
  void tagHoldsNoTableUntilItsFirstValue() {
    TagCardinalityHandler handler = new TagCardinalityHandler("peer.hostname", 512);
    assertEquals(0, handler.tableCapacity());
    handler.register("a");
    assertEquals(8, handler.tableCapacity());
  }

  @Test
  void tagTableGrowsToFitItsValuesAndKeepsThemFindable() {
    TagCardinalityHandler handler = new TagCardinalityHandler("peer.hostname", 512);
    UTF8BytesString[] first = new UTF8BytesString[100];
    for (int i = 0; i < first.length; ++i) {
      first[i] = handler.register("host-" + i);
    }
    assertEquals(256, handler.tableCapacity());
    for (int i = 0; i < first.length; ++i) {
      assertSame(first[i], handler.register("host-" + i));
      assertEquals("peer.hostname:host-" + i, first[i].toString());
    }
  }

  @Test
  void tagResetSizesTheNextTableAndReusesAcrossSizes() {
    TagCardinalityHandler handler = new TagCardinalityHandler("peer.hostname", 512);
    UTF8BytesString[] first = new UTF8BytesString[100];
    for (int i = 0; i < first.length; ++i) {
      first[i] = handler.register("host-" + i);
    }
    handler.reset();
    assertEquals(256, handler.tableCapacity());
    for (int i = 0; i < 3; ++i) {
      assertSame(first[i], handler.register("host-" + i));
    }
    handler.reset();
    assertEquals(8, handler.tableCapacity());
    assertSame(first[2], handler.register("host-2"));
    // The first reset ends the cycle that registered host-2; the second ends an empty cycle,
    // which releases the tables.
    handler.reset();
    handler.reset();
    assertEquals(0, handler.tableCapacity());
  }
}
