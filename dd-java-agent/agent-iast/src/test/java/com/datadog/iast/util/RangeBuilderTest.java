package com.datadog.iast.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import com.datadog.iast.taint.Ranges;
import org.junit.jupiter.api.Test;

class RangeBuilderTest {
  private static final int MAX_SIZE = 8;
  private static final int ARRAY_CHUNK_SIZE = 5;

  @Test
  void testEmptyBuilder() {
    // given
    RangeBuilder builder = new RangeBuilder();
    // when
    int size = builder.size();
    // then
    assertEquals(0, size);
    assertTrue(builder.isEmpty());
    assertSame(Ranges.EMPTY, builder.toArray());
  }

  @Test
  void testOverCapacity() {
    // given
    RangeBuilder builder = new RangeBuilder(1);
    builder.add(range(0));
    // when
    boolean addOne = builder.add(range(1));
    // then
    assertFalse(addOne);
    // when
    boolean addRange = builder.add(new Range[] {range(1)});
    // then
    assertFalse(addRange);
  }

  @Test
  void testSingleElementBuilder() {
    // given
    RangeBuilder builder = new RangeBuilder(MAX_SIZE, ARRAY_CHUNK_SIZE);
    // when: add single element to the head
    // 0
    builder.add(range(0));
    // then: single optimized entry is created
    assertEquals(1, builder.size());

    assertInstanceOf(RangeBuilder.SingleEntry.class, builder.head);
    assertEquals(1, builder.head.size());

    assertSame(builder.head, builder.tail);

    Range[] ranges = builder.toArray();
    assertEquals(1, ranges.length);
    assertEquals(0, ranges[0].getStart());
    // when: add elements up to the max chunk
    for (int start = 1; start <= ARRAY_CHUNK_SIZE; start++) {
      // 1, 2, 3, 4, 5
      builder.add(range(start));
    }
    // then: elements are appended to the builder
    assertEquals(ARRAY_CHUNK_SIZE + 1, builder.size());

    assertInstanceOf(RangeBuilder.SingleEntry.class, builder.head);
    assertEquals(1, builder.head.size());

    assertInstanceOf(RangeBuilder.ArrayEntry.class, builder.tail);
    assertEquals(ARRAY_CHUNK_SIZE, builder.tail.size());
    assertNotSame(builder.head, builder.tail);

    ranges = builder.toArray();
    assertEquals(ARRAY_CHUNK_SIZE + 1, ranges.length);
    // 0, 1, 2, 3, 4, 5
    assertStartsMatchIndexes(ranges);
    // when: add elements again up to the chunk size
    for (int index = 0; index < ARRAY_CHUNK_SIZE; index++) {
      // 6, 7, 8, 9, 10
      builder.add(range(index + ARRAY_CHUNK_SIZE + 1));
    }
    // then: some elements must be discarded
    assertEquals(MAX_SIZE, builder.size(), "adding one by one we should not go over threshold");

    assertInstanceOf(RangeBuilder.SingleEntry.class, builder.head);

    assertInstanceOf(RangeBuilder.ArrayEntry.class, builder.head.next);

    assertInstanceOf(RangeBuilder.ArrayEntry.class, builder.tail);
    assertEquals(MAX_SIZE - ARRAY_CHUNK_SIZE - 1, builder.tail.size());
    assertNotSame(builder.head, builder.tail);
    assertNotSame(builder.head.next, builder.tail);
    assertSame(builder.head.next.next, builder.tail);

    ranges = builder.toArray();
    assertEquals(MAX_SIZE, ranges.length, "the builder should honor the max size");
    // 0, 1, 2, 3, 4, 5, 6, 7
    assertStartsMatchIndexes(ranges);
  }

  @Test
  void testArrayBuilder() {
    // given
    RangeBuilder builder = new RangeBuilder(MAX_SIZE, ARRAY_CHUNK_SIZE);
    // when: add initial array of chunk size
    // 0, 1, 2, 3, 4
    builder.add(rangesFrom(0, ARRAY_CHUNK_SIZE));
    // then: initial array is created
    assertFalse(builder.isEmpty());

    assertInstanceOf(RangeBuilder.FixedArrayEntry.class, builder.head);
    assertEquals(ARRAY_CHUNK_SIZE, builder.head.size());

    assertSame(builder.head, builder.tail);

    Range[] ranges = builder.toArray();
    assertEquals(ARRAY_CHUNK_SIZE, ranges.length);
    // 0, 1, 2, 3, 4
    assertStartsMatchIndexes(ranges);
    // when: add array again up to the chunk size
    // 5, 6, 7, 8, 9
    builder.add(rangesFrom(ARRAY_CHUNK_SIZE, ARRAY_CHUNK_SIZE));
    // then: second array is created reusing the arrays
    assertTrue(builder.size() > MAX_SIZE, "adding arrays we can go over threshold");
    assertFalse(builder.isEmpty());

    assertInstanceOf(RangeBuilder.FixedArrayEntry.class, builder.head);
    assertEquals(ARRAY_CHUNK_SIZE, builder.head.size());

    assertInstanceOf(RangeBuilder.FixedArrayEntry.class, builder.tail);
    assertEquals(
        ARRAY_CHUNK_SIZE,
        builder.tail.size(),
        "arrays should not be chunked when inserted"
    );

    ranges = builder.toArray();
    assertEquals(MAX_SIZE, ranges.length, "the builder should honor the max size");
    // 0, 1, 2, 3, 4, 5, 6, 7
    assertStartsMatchIndexes(ranges);
  }

  @Test
  void testArrayBuilderWithOffset() {
    // given
    RangeBuilder builder = new RangeBuilder(MAX_SIZE, ARRAY_CHUNK_SIZE);
    // when: add initial array of chunk size without offset
    // 0, 1, 2, 3, 4
    builder.add(rangesFrom(0, ARRAY_CHUNK_SIZE));
    // then: initial array is created
    assertFalse(builder.isEmpty());

    assertInstanceOf(RangeBuilder.FixedArrayEntry.class, builder.head);
    assertEquals(ARRAY_CHUNK_SIZE, builder.head.size());

    assertSame(builder.head, builder.tail);

    Range[] ranges = builder.toArray();
    assertEquals(ARRAY_CHUNK_SIZE, ranges.length);
    // 0, 1, 2, 3, 4
    assertStartsMatchIndexes(ranges);
    // when: add array again up to the chunk size with offset
    // 5, 6, 7, 8, 9
    builder.add(rangesFrom(0, ARRAY_CHUNK_SIZE), ARRAY_CHUNK_SIZE);
    // then: second array is created reusing the arrays
    assertTrue(builder.size() > MAX_SIZE, "adding arrays we can go over threshold");
    assertFalse(builder.isEmpty());

    assertInstanceOf(RangeBuilder.FixedArrayEntry.class, builder.head);
    assertEquals(ARRAY_CHUNK_SIZE, builder.head.size());

    assertInstanceOf(RangeBuilder.FixedArrayEntry.class, builder.tail);
    assertEquals(
        ARRAY_CHUNK_SIZE,
        builder.tail.size(),
        "arrays should not be chunked when inserted"
    );

    ranges = builder.toArray();
    assertEquals(MAX_SIZE, ranges.length, "the builder should honor the max size");
    // 0, 1, 2, 3, 4, 5, 6, 7
    assertStartsMatchIndexes(ranges);
  }

  @Test
  void testMixedElements() {
    // given
    RangeBuilder builder = new RangeBuilder(MAX_SIZE, ARRAY_CHUNK_SIZE);
    // when
    for (int start = 0; start < 3; start++) {
      // 0 (single), [1, 2] (array)
      builder.add(range(start));
    }
    // [3, 4] (compacted into previous array)
    builder.add(rangesFrom(3, 2));
    for (int start = 5; start < 10; start++) {
      // [5] (compacted into previous], [6, 7] (array), [8, 9] (skipped)
      builder.add(range(start));
    }
    // then
    RangeBuilder.Entry head = builder.head;
    assertInstanceOf(RangeBuilder.SingleEntry.class, head);
    assertEquals(1, head.size());

    RangeBuilder.Entry next = builder.head.next;
    assertInstanceOf(RangeBuilder.ArrayEntry.class, next);
    assertEquals(5, next.size());

    RangeBuilder.Entry tail = next.next;
    assertSame(builder.tail, tail);
    assertInstanceOf(RangeBuilder.ArrayEntry.class, tail);
    assertEquals(2, tail.size());

    Range[] ranges = builder.toArray();
    assertEquals(MAX_SIZE, ranges.length, "the builder should honor the max size");
    // 0, 1, 2, 3, 4, 5, 6, 7
    assertStartsMatchIndexes(ranges);
  }

  @Test
  void testSingleEntry() {
    // when
    RangeBuilder.SingleEntry entry = new RangeBuilder.SingleEntry(range(0));
    // then
    assertEquals(1, entry.size());
    Range[] ranges = entry.toArray();
    assertEquals(1, ranges.length);
    assertSame(entry.range, ranges[0]);
    // when
    Range[] target = new Range[] {null, range(1)};
    entry.arrayCopy(target, 0);
    // then
    assertSame(entry.range, target[0]);
    // when: copy before zero
    int copied = entry.arrayCopy(target, -1);
    // then
    assertEquals(0, copied);
    // when: copy after length
    int copied2 = entry.arrayCopy(target, target.length);
    // then
    assertEquals(0, copied2);
  }

  @Test
  void testArrayEntry() {
    // when
    RangeBuilder.ArrayEntry entry = new RangeBuilder.ArrayEntry(4);
    entry.add(range(0));
    // then
    assertEquals(1, entry.size());
    Range[] ranges = entry.toArray();
    assertEquals(1, ranges.length);
    assertSame(entry.ranges[0], ranges[0]);
    // when
    entry.add(range(1));
    // then
    assertEquals(2, entry.size());
    ranges = entry.toArray();
    assertEquals(2, ranges.length);
    assertSame(entry.ranges[0], ranges[0]);
    assertSame(entry.ranges[1], ranges[1]);
    // when
    Range[] target = new Range[] {null, null, range(1)};
    entry.arrayCopy(target, 0);
    // then
    assertSame(entry.ranges[0], target[0]);
    assertSame(entry.ranges[1], target[1]);
    // when: fill the array
    entry.add(range(2));
    entry.add(range(3));
    // then
    assertSame(entry.ranges, entry.toArray());
    // when
    Range[] target2 = new Range[] {range(-1), null, null, null, null};
    entry.arrayCopy(target2, 1);
    // then
    assertSame(entry.ranges[0], target2[1]);
    assertSame(entry.ranges[1], target2[2]);
    assertSame(entry.ranges[2], target2[3]);
    assertSame(entry.ranges[3], target2[4]);
    // when: copy before zero
    int copied = entry.arrayCopy(target, -1);
    // then
    assertEquals(0, copied);
    // when: copy after length
    int copied2 = entry.arrayCopy(target, target.length);
    // then
    assertEquals(0, copied2);
  }

  @Test
  void testFixedEntry() {
    // when
    RangeBuilder.FixedArrayEntry entry =
        new RangeBuilder.FixedArrayEntry(new Range[] {range(0), range(1)}, 0);
    // then
    assertEquals(2, entry.size());
    assertSame(entry.ranges, entry.toArray());
    // when
    Range[] target = new Range[] {null, null, range(2)};
    entry.arrayCopy(target, 0);
    // then
    assertSame(entry.ranges[0], target[0]);
    assertSame(entry.ranges[1], target[1]);
    // when: copy before zero
    int copied = entry.arrayCopy(target, -1);
    // then
    assertEquals(0, copied);
    // when: copy after length
    int copied2 = entry.arrayCopy(target, target.length);
    // then
    assertEquals(0, copied2);
  }

  @Test
  void testFixedEntryWithOffset() {
    // when
    RangeBuilder.FixedArrayEntry entry =
        new RangeBuilder.FixedArrayEntry(new Range[] {range(1), range(2)}, 10);
    // then
    assertEquals(2, entry.size());
    Range[] ranges = entry.toArray();
    assertEquals(2, ranges.length);
    assertEquals(11, ranges[0].getStart());
    assertEquals(12, ranges[1].getStart());
    // when
    Range[] target = new Range[] {range(10), null, null};
    entry.arrayCopy(target, 1);
    // then
    assertEquals(10, target[0].getStart());
    assertEquals(11, target[1].getStart());
    assertEquals(12, target[2].getStart());
    // when: copy before zero
    int copied = entry.arrayCopy(target, -1);
    // then
    assertEquals(0, copied);
    // when: copy after length
    int copied2 = entry.arrayCopy(target, target.length);
    // then
    assertEquals(0, copied2);
  }

  static Range range(int start) {
    return new Range(start, 1, new Source((byte) 0, "name-" + start, "value-" + start), 0);
  }

  /**
   * Builds {@code count} consecutive ranges starting at {@code firstStart}.
   */
  private static Range[] rangesFrom(int firstStart, int count) {
    Range[] ranges = new Range[count];
    for (int index = 0; index < count; index++) {
      ranges[index] = range(firstStart + index);
    }
    return ranges;
  }

  private static void assertStartsMatchIndexes(Range[] ranges) {
    for (int index = 0; index < ranges.length; index++) {
      assertEquals(index, ranges[index].getStart());
    }
  }
}
