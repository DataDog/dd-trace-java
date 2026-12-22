package com.datadog.iast.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverter;

/** Ranges are written as inclusive {@code from..to} cells, as in Groovy ranges. */
public class RangedTest {

  private static final String CHARACTERS = "abcdefghijklmnopqrstuvwxyz";

  @TableTest({
    "scenario       | rangeA | rangeB | expected",
    "before         | 4..8   | 0..3   | false   ",
    "touching start | 4..8   | 0..4   | true    ",
    "overlaps start | 4..8   | 0..6   | true    ",
    "covers to end  | 4..8   | 0..8   | true    ",
    "covers all     | 4..8   | 0..10  | true    ",
    "inside         | 4..8   | 5..6   | true    ",
    "overlaps end   | 4..8   | 6..10  | true    ",
    "after          | 4..8   | 9..10  | false   "
  })
  void testIntersectOperation(Ranged rangeA, Ranged rangeB, boolean expected) {
    // when
    boolean intersects = rangeA.intersects(rangeB);

    // then
    assertEquals(
        expected,
        intersects,
        "'"
            + letters(rangeA)
            + "' "
            + (expected ? "should" : "should not")
            + " intersect '"
            + letters(rangeB)
            + "'");
  }

  @TableTest({
    "scenario       | rangeA | rangeB | expected",
    "before         | 4..8   | 0..3   | false   ",
    "touching start | 4..8   | 0..4   | false   ",
    "overlaps start | 4..8   | 0..6   | false   ",
    "covers to end  | 4..8   | 0..8   | false   ",
    "covers all     | 4..8   | 0..10  | false   ",
    "inside         | 4..8   | 5..6   | true    ",
    "overlaps end   | 4..8   | 6..10  | false   ",
    "after          | 4..8   | 9..10  | false   "
  })
  void testContainsOperation(Ranged rangeA, Ranged rangeB, boolean expected) {
    // when
    boolean contains = rangeA.contains(rangeB);

    // then
    assertEquals(
        expected,
        contains,
        "'"
            + letters(rangeA)
            + "' "
            + (expected ? "should" : "should not")
            + " contain '"
            + letters(rangeB)
            + "'");
  }

  @TableTest({
    "scenario       | rangeA | rangeB | expected    ",
    "before         | 4..8   | 0..3   | [4..8]      ",
    "touching start | 4..8   | 0..4   | [5..8]      ",
    "overlaps start | 4..8   | 0..6   | [7..8]      ",
    "covers to end  | 4..8   | 0..8   | []          ",
    "covers all     | 4..8   | 0..10  | []          ",
    "inside         | 4..8   | 5..6   | [4..4, 7..8]",
    "overlaps end   | 4..8   | 6..10  | [4..5]      ",
    "after          | 4..8   | 9..10  | [4..8]      "
  })
  void testRemoveOperation(Ranged rangeA, Ranged rangeB, List<Ranged> expected) {
    // when
    List<Ranged> result = rangeA.remove(rangeB);

    // then
    List<String> expectedNotation = notations(expected);
    assertEquals(
        expectedNotation,
        notations(result),
        "'"
            + letters(rangeA)
            + "' minus '"
            + letters(rangeB)
            + "' should equal to "
            + lettersList(expected));
  }

  /** Converts an inclusive {@code from..to} cell to a {@link Ranged}. */
  @TypeConverter
  public static Ranged toRanged(String cell) {
    int separator = cell.indexOf("..");
    assertTrue(separator > 0, cell);
    int from = Integer.parseInt(cell.substring(0, separator).trim());
    int to = Integer.parseInt(cell.substring(separator + 2).trim());
    return Ranged.build(from, to - from + 1);
  }

  private static String notation(Ranged range) {
    return range.getStart() + ".." + (range.getStart() + range.getLength() - 1);
  }

  private static List<String> notations(List<Ranged> ranges) {
    List<String> result = new ArrayList<>(ranges.size());
    for (Ranged range : ranges) {
      result.add(notation(range));
    }
    return result;
  }

  private static String letters(Ranged range) {
    return CHARACTERS.substring(range.getStart(), range.getStart() + range.getLength());
  }

  private static String lettersList(List<Ranged> ranges) {
    List<String> result = new ArrayList<>(ranges.size());
    for (Ranged range : ranges) {
      result.add("'" + letters(range) + "'");
    }
    return "[" + String.join(", ", result) + "]";
  }
}
