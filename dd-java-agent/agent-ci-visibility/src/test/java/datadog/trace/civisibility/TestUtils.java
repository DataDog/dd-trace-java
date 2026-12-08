package datadog.trace.civisibility;

import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class TestUtils {

  private TestUtils() {}

  public static BitSet lines(int... setBits) {
    return bitset(setBits);
  }

  public static BitSet lines(Collection<Integer> lineNumbers) {
    BitSet lines = new BitSet();
    for (int lineNumber : lineNumbers) {
      lines.set(lineNumber);
    }
    return lines;
  }

  /** Converts line numbers keyed by path into line sets keyed by path. */
  public static Map<String, BitSet> linesByPath(Map<String, List<Integer>> lineNumbersByPath) {
    Map<String, BitSet> linesByPath = new HashMap<>();
    for (Map.Entry<String, List<Integer>> entry : lineNumbersByPath.entrySet()) {
      linesByPath.put(entry.getKey(), lines(entry.getValue()));
    }
    return linesByPath;
  }

  public static BitSet bitset(int... setBits) {
    BitSet bitSet = new BitSet();
    for (int bit : setBits) {
      bitSet.set(bit);
    }
    return bitSet;
  }
}
