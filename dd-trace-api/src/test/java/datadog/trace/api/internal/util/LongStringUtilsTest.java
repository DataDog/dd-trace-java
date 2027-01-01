package datadog.trace.api.internal.util;

import static datadog.trace.api.internal.util.LongStringUtils.parseUnsignedLongHex;
import static datadog.trace.api.internal.util.LongStringUtils.parseUnsignedLongHexOrZero;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import java.math.BigInteger;
import java.util.Random;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class LongStringUtilsTest {
  /**
   * The non-throwing parse agrees with {@link LongStringUtils#parseUnsignedLongHex} wherever that
   * succeeds, and yields zero wherever it throws.
   */
  @TableTest({
    "scenario                | hex                  | start | length | lowerCaseOnly",
    "null input              |                      | 0     | 1      | false        ",
    "empty input             | ''                   | 0     | 0      | false        ",
    "negative start          | 00                   | -1    | 1      | false        ",
    "past the end            | 00                   | 1     | 2      | false        ",
    "single zero             | 0                    | 0     | 1      | false        ",
    "one                     | 1                    | 0     | 1      | false        ",
    "max                     | ffffffffffffffff     | 0     | 16     | true         ",
    "max upper-case allowed  | FFFFFFFFFFFFFFFF     | 0     | 16     | false        ",
    "upper-case rejected     | FFFFFFFFFFFFFFFF     | 0     | 16     | true         ",
    "leading zeros beyond 16 | 0000ffffffffffffffff | 0     | 20     | false        ",
    "17 significant digits   | 10000000000000000    | 0     | 17     | false        ",
    "illegal character       | ffffffffffffffzf     | 0     | 16     | false        ",
    "minus sign              | -1                   | 0     | 2      | false        ",
    "fullwidth zero counts   | ０1000000000000000   | 0     | 17     | false        ",
    "sub-range               | xx2ayy               | 2     | 2      | true         "
  })
  void agreesWithTheThrowingParse(String hex, int start, int length, boolean lowerCaseOnly) {
    long expected;
    try {
      expected = parseUnsignedLongHex(hex, start, length, lowerCaseOnly);
    } catch (NumberFormatException e) {
      expected = 0;
    }

    assertEquals(expected, parseUnsignedLongHexOrZero(hex, start, length, lowerCaseOnly));
  }

  /**
   * Significant digits are counted within the range, not from the start of the string.
   */
  @Test
  void rejectsMoreThanSixteenSignificantDigitsAtAnOffset() {
    assertEquals(0, parseUnsignedLongHexOrZero("x10000000000000001", 1, 17, false));
    assertEquals(0x1L, parseUnsignedLongHexOrZero("x00000000000000001", 1, 17, false));
  }

  // The decimal range parsers give the same result, or a NumberFormatException, as their String
  // counterparts on the same chars.
  private static final String[] EDGES = {
      "",
      "0",
      "+",
      "-",
      "+0",
      "-0",
      "00",
      "007",
      "-1",
      "+1",
      "++1",
      "1+",
      " 1",
      "1 ",
      "a",
      "12a4",
      "٣", // ARABIC-INDIC DIGIT THREE, a digit to Character.digit
      "1٠2",
      String.valueOf(Integer.MAX_VALUE),
      plusOne(Integer.MAX_VALUE),
      String.valueOf(Integer.MIN_VALUE),
      minusOne(Integer.MIN_VALUE),
      "+" + Integer.MAX_VALUE,
      String.valueOf(Long.MAX_VALUE),
      plusOne(Long.MAX_VALUE),
      String.valueOf(Long.MIN_VALUE),
      minusOne(Long.MIN_VALUE),
      "+" + Long.MAX_VALUE,
      "999999999999999999", // the longest that always fits a signed long
      "1000000000000000000",
      Long.toUnsignedString(-1L), // unsigned max
      new BigInteger(Long.toUnsignedString(-1L)).add(BigInteger.ONE).toString(),
      "28446744073709551615",
      "00000000000000000001",
      "000000000000000000001",
      "+8446744073709551615",
      "1844674407370955161a",
      "184467440737095516150"
  };

  private static String plusOne(long value) {
    return BigInteger.valueOf(value).add(BigInteger.ONE).toString();
  }

  private static String minusOne(long value) {
    return BigInteger.valueOf(value).subtract(BigInteger.ONE).toString();
  }

  /**
   * The outcome of a parse: its value, or "NFE".
   */
  private static String outcome(Callable<?> parse) {
    try {
      return String.valueOf(parse.call());
    } catch (NumberFormatException e) {
      return "NFE";
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static void assertSameOutcomes(String s) {
    // embedded in a non-String CharSequence, with chars around it
    StringBuilder padded = new StringBuilder("x9").append(s).append("7y");
    int start = 2;
    int end = 2 + s.length();
    assertEquals(outcome(() -> Long.parseLong(s)), outcome(() -> LongStringUtils.parseLong(
        padded,
        start,
        end
    )), () -> "parseLong '" + s + "'");
    assertEquals(outcome(() -> Integer.parseInt(s)), outcome(() -> LongStringUtils.parseInt(
        padded,
        start,
        end
    )), () -> "parseInt '" + s + "'");
    assertEquals(outcome(() -> LongStringUtils.parseUnsignedLong(s)), outcome(() -> LongStringUtils.parseUnsignedLong(
        padded,
        start,
        end
    )), () -> "parseUnsignedLong '" + s + "'");
  }

  @Test
  void decimalRangesMatchTheStringParsersOnEdgeCases() {
    for (String edge : EDGES) {
      assertSameOutcomes(edge);
    }
  }

  @Test
  void decimalRangesMatchTheStringParsersOnRandomInput() {
    char[] alphabet = {'0', '1', '5', '9', '+', '-', 'a', ' ', '٣'};
    Random random = new Random(42);
    for (int run = 0; run < 50_000; run++) {
      int length = random.nextInt(22);
      StringBuilder s = new StringBuilder();
      for (int i = 0; i < length; i++) {
        // mostly digits, so values near every length boundary come up
        s.append(
            random.nextInt(6) == 0
            ? alphabet[random.nextInt(alphabet.length)]
            : (char) ('0' + random.nextInt(10))
        );
      }
      assertSameOutcomes(s.toString());
    }
  }

  @Test
  void decimalRangesMatchOnRandomNumbersOfEveryMagnitude() {
    Random random = new Random(7);
    for (int run = 0; run < 20_000; run++) {
      long value = random.nextLong() >>> random.nextInt(64);
      assertSameOutcomes(Long.toUnsignedString(value));
      assertSameOutcomes(Long.toString(value));
      assertSameOutcomes(Long.toString(-value));
      assertSameOutcomes(Integer.toString((int) value));
    }
  }

  @Test
  void decimalRangesRejectNullAndEmptyRanges() {
    assertThrows(NumberFormatException.class, () -> LongStringUtils.parseLong(null, 0, 0));
    assertThrows(NumberFormatException.class, () -> LongStringUtils.parseInt(null, 0, 0));
    assertThrows(NumberFormatException.class, () -> LongStringUtils.parseUnsignedLong(null, 0, 0));
    assertThrows(NumberFormatException.class, () -> LongStringUtils.parseLong("123", 1, 1));
    assertThrows(NumberFormatException.class, () -> LongStringUtils.parseInt("123", 2, 1));
  }

  /**
   * A range must lie within the view, even one whose {@code charAt} reads past its own end into a
   * backing string, like {@code SubSequence} does.
   */
  @Test
  void decimalRangesRejectARangeOutsideTheView() {
    // "12", backed by "9123"
    CharSequence twelve = new LenientView("9123", 1, 2);
    assertEquals(12, LongStringUtils.parseLong(twelve, 0, 2));
    assertEquals(12, LongStringUtils.parseInt(twelve, 0, 2));
    assertEquals(12, LongStringUtils.parseUnsignedLong(twelve, 0, 2));
    // [0, 3) would read the backing string's "3" and parse 123
    assertThrows(NumberFormatException.class, () -> LongStringUtils.parseLong(twelve, 0, 3));
    assertThrows(NumberFormatException.class, () -> LongStringUtils.parseInt(twelve, 0, 3));
    assertThrows(NumberFormatException.class, () -> LongStringUtils.parseUnsignedLong(twelve, 0, 3));
    assertThrows(NumberFormatException.class, () -> LongStringUtils.parseLong(twelve, -1, 2));
    // a past-end range long enough for the unsigned digits path
    CharSequence longView = new LenientView("1" + Long.toUnsignedString(-1L), 1, 19);
    assertThrows(NumberFormatException.class, () -> LongStringUtils.parseUnsignedLong(
        longView,
        0,
        20
    ));
  }

  /**
   * A view that, like {@code SubSequence}, doesn't bounds-check {@code charAt}.
   */
  private static final class LenientView implements CharSequence {
    private final String backing;
    private final int offset;
    private final int length;

    LenientView(String backing, int offset, int length) {
      this.backing = backing;
      this.offset = offset;
      this.length = length;
    }

    @Override
    public int length() {
      return length;
    }

    @Override
    public char charAt(int index) {
      return backing.charAt(offset + index);
    }

    @Override
    public CharSequence subSequence(int start, int end) {
      return backing.substring(offset + start, offset + end);
    }

    @Override
    public String toString() {
      return backing.substring(offset, offset + length);
    }
  }
}
