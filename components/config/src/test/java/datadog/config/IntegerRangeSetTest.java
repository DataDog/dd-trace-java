package datadog.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.BitSet;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class IntegerRangeSetTest {
  @TableTest({
    "scenario        | integers             | ranges     ",
    "empty           | []                   | ''         ",
    "single integer  | [405]                | 405        ",
    "two integers    | [404, 405]           | 404-405    ",
    "ranges and gaps | [400, 401, 402, 405] | 400-402,405",
    "separate ranges | [1, 2, 3, 7, 9, 10]  | 1-3,7,9-10 "
  })
  void rendersRanges(int[] integers, String ranges) {
    assertEquals(ranges, IntegerRangeSet.of(bits(integers)).toString());
  }

  @Test
  void containsSetIntegersOnly() {
    IntegerRangeSet set = IntegerRangeSet.of(bits(400, 401));

    assertTrue(set.contains(400));
    assertTrue(set.contains(401));
    assertFalse(set.contains(402));
    assertFalse(set.contains(-1));
  }

  @Test
  void isUnaffectedByChangesToBitSets() {
    BitSet bits = bits(400);
    IntegerRangeSet set = IntegerRangeSet.of(bits);
    bits.set(401);
    set.toBitSet().set(402);

    assertFalse(set.contains(401));
    assertFalse(set.contains(402));
    assertEquals(bits(400), set.toBitSet());
  }

  @Test
  void equalsSetsOfSameIntegers() {
    IntegerRangeSet set = IntegerRangeSet.of(bits(400, 401));

    assertEquals(IntegerRangeSet.of(bits(400, 401)), set);
    assertEquals(IntegerRangeSet.of(bits(400, 401)).hashCode(), set.hashCode());
    assertNotEquals(IntegerRangeSet.of(bits(400)), set);
    assertNotEquals(set, bits(400, 401));
  }

  private static BitSet bits(int... integers) {
    BitSet bits = new BitSet();
    for (int integer : integers) {
      bits.set(integer);
    }
    return bits;
  }
}
