package datadog.trace.civisibility;

import java.util.BitSet;

public final class TestUtils {

  private TestUtils() {}

  public static BitSet lines(int... setBits) {
    return bitset(setBits);
  }

  public static BitSet bitset(int... setBits) {
    BitSet bitSet = new BitSet();
    for (int bit : setBits) {
      bitSet.set(bit);
    }
    return bitSet;
  }
}
