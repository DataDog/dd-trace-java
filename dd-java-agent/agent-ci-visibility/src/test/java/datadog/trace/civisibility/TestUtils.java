package datadog.trace.civisibility;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class TestUtils {

  /** Cell text standing for a null value inside table collections, which cannot hold nulls. */
  public static final String NULL_TOKEN = "null";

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

  /** Returns null when the value is the {@link #NULL_TOKEN}, the value itself otherwise. */
  public static String nullIfToken(String value) {
    return NULL_TOKEN.equals(value) ? null : value;
  }

  /** Reads a UTF-8 classpath resource relative to {@code owner}, normalizing CRLF to LF. */
  public static String readResource(Class<?> owner, String name) throws IOException {
    try (InputStream in = owner.getResourceAsStream(name)) {
      if (in == null) {
        throw new IOException("Resource not found: " + name + " relative to " + owner.getName());
      }
      return readFully(in).replace("\r\n", "\n");
    }
  }

  /** Reads all bytes from {@code in} as a UTF-8 string. */
  public static String readFully(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    int n;
    while ((n = in.read(buffer)) != -1) {
      out.write(buffer, 0, n);
    }
    return new String(out.toByteArray(), StandardCharsets.UTF_8);
  }
}
