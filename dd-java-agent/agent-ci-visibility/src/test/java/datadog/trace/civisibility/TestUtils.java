package datadog.trace.civisibility;

import static java.nio.charset.StandardCharsets.UTF_8;
import datadog.communication.util.IOUtils;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class TestUtils {
  /**
   * Cell text standing for a null value inside table collections, which cannot hold nulls.
   */
  public static final String NULL_TOKEN = "null";

  private TestUtils() {
  }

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

  /**
   * Converts line numbers keyed by path into line sets keyed by path.
   */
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

  /**
   * Returns null when the value is the {@link #NULL_TOKEN}, the value itself otherwise.
   */
  public static String nullIfToken(String value) {
    return NULL_TOKEN.equals(value) ? null : value;
  }

  /**
   * Reads a classpath resource as a UTF-8 string, keeping its exact content.
   */
  public static String readResource(String resourceName) throws IOException {
    try (InputStream input = TestUtils.class.getClassLoader().getResourceAsStream(resourceName)) {
      return IOUtils.readFully(input, UTF_8);
    }
  }

  /**
   * Reads a UTF-8 classpath resource relative to {@code owner}, normalizing CRLF to LF.
   */
  public static String readResource(Class<?> owner, String name) throws IOException {
    try (InputStream in = owner.getResourceAsStream(name)) {
      if (in == null) {
        throw new IOException("Resource not found: " + name + " relative to " + owner.getName());
      }
      return readFully(in).replace("\r\n", "\n");
    }
  }

  /**
   * Reads all bytes from {@code in} as a UTF-8 string.
   */
  public static String readFully(InputStream in) throws IOException {
    return IOUtils.readFully(in, UTF_8);
  }

  /**
   * Resolves a classpath resource to its absolute file system path.
   */
  public static Path resourcePath(String resourceName) throws URISyntaxException {
    return Paths.get(TestUtils.class.getClassLoader().getResource(resourceName).toURI());
  }
}
