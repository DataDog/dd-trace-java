package datadog.trace.instrumentation.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import org.junit.jupiter.api.Test;

class QueryParametersTest {

  /** A mutable value, turned into a string when bound. */
  static final class CountingValue {
    int conversions;

    @Override
    public String toString() {
      conversions++;
      return "value";
    }
  }

  /** A number whose digits are written out only when asked. */
  static final class CountingBigInteger extends BigInteger {
    int conversions;

    CountingBigInteger(BigInteger value) {
      super(value.toByteArray());
    }

    @Override
    public String toString() {
      conversions++;
      return super.toString();
    }
  }

  /** A long text that counts how much of it is read. */
  static final class CountingText implements CharSequence {
    final int length = 100_000;
    int conversions;
    int charsRead;

    @Override
    public int length() {
      return length;
    }

    @Override
    public char charAt(int index) {
      charsRead++;
      return 'x';
    }

    @Override
    public CharSequence subSequence(int start, int end) {
      throw new UnsupportedOperationException();
    }

    @Override
    public String toString() {
      conversions++;
      return new String(new char[length]);
    }
  }

  // Copying a whole mutable text costs far more than the part that can be reported.
  @Test
  void mutableTextsAreReadOnlyUpToTheLimit() {
    QueryParameters queryParameters = new QueryParameters();
    CountingText text = new CountingText();

    queryParameters.bind(1, "setObject", text);

    assertEquals(0, text.conversions);
    assertTrue(text.charsRead <= QueryParameters.MAX_VALUE_LENGTH + 1);
  }

  // Writing out the digits of a huge number costs far more than the part that can be reported.
  @Test
  void numbersTooLongToReportAreNotConverted() {
    QueryParameters queryParameters = new QueryParameters();
    CountingBigInteger number = new CountingBigInteger(BigInteger.TEN.pow(5000));

    queryParameters.bind(1, "setObject", number);

    assertEquals(0, number.conversions);
  }

  @Test
  void valuesBeyondThePositionLimitAreNotConverted() {
    QueryParameters queryParameters = new QueryParameters();
    CountingValue kept = new CountingValue();
    CountingValue dropped = new CountingValue();

    queryParameters.bind(64, "setObject", kept);
    queryParameters.bind(65, "setObject", dropped);

    assertEquals(1, kept.conversions);
    assertEquals(0, dropped.conversions);
  }

  @Test
  void namesThatDifferByCaseOrPrefixMayBeTheSameParameter() {
    assertTrue(QueryParameters.mayBeSameParameter("ORDER_ID", "order_id"));
    assertTrue(QueryParameters.mayBeSameParameter("@order_id", "ORDER_ID"));
    assertTrue(QueryParameters.mayBeSameParameter(":order_id", "order_id"));
    assertFalse(QueryParameters.mayBeSameParameter("order_id", "order_ids"));
    assertFalse(QueryParameters.mayBeSameParameter("order_id", "customer_id"));
  }

  @Test
  void valuesBeyondTheNameLimitAreNotConverted() {
    QueryParameters queryParameters = new QueryParameters();
    for (int i = 0; i < 64; i++) {
      queryParameters.bind("name" + i, "setString", "value");
    }
    CountingValue dropped = new CountingValue();

    queryParameters.bind("name64", "setObject", dropped);

    assertEquals(0, dropped.conversions);
  }
}
