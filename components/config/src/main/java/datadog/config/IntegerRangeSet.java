package datadog.config;

import java.util.BitSet;

/**
 * An immutable set of non-negative integers, such as HTTP status codes, configured as integer
 * ranges like {@code 400-403,405}.
 */
public final class IntegerRangeSet {
  private final BitSet bits;

  private IntegerRangeSet(BitSet bits) {
    this.bits = bits;
  }

  /**
   * Creates a set from the set bits of a {@link BitSet}.
   *
   * @param bits the integers of the set, as set bits
   * @return a set of the integers, unaffected by later changes to {@code bits}
   */
  public static IntegerRangeSet of(BitSet bits) {
    return new IntegerRangeSet((BitSet) bits.clone());
  }

  /**
   * Tells whether an integer belongs to the set.
   *
   * @param value the integer
   * @return whether the set contains the integer
   */
  public boolean contains(int value) {
    return value >= 0 && this.bits.get(value);
  }

  /**
   * Returns the integers of the set as a {@link BitSet}, for code that still needs one.
   *
   * @return a new {@link BitSet} with a bit set for each integer of the set
   */
  public BitSet toBitSet() {
    return (BitSet) this.bits.clone();
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof IntegerRangeSet && this.bits.equals(((IntegerRangeSet) o).bits);
  }

  @Override
  public int hashCode() {
    return this.bits.hashCode();
  }

  /**
   * Returns the set as integer ranges, such as {@code 400-403,405}.
   *
   * @return the comma-separated integers and ranges of the set, in increasing order
   */
  @Override
  public String toString() {
    StringBuilder builder = new StringBuilder();
    int start = this.bits.nextSetBit(0);
    while (start >= 0) {
      int last = this.bits.nextClearBit(start) - 1;
      if (builder.length() > 0) {
        builder.append(',');
      }
      builder.append(start);
      if (last > start) {
        builder.append('-').append(last);
      }
      start = this.bits.nextSetBit(last + 1);
    }
    return builder.toString();
  }
}
