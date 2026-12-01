package datadog.trace.agent.tooling.bytebuddy.matcher;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import javax.annotation.Nullable;

/**
 * Prototype: checks a class file for needles in one pass over its constant pool, without allocating
 * per entry, and reads its direct supertypes from the header. A needle that is absent rules out
 * every matcher that needs it, exactly; a needle that is present proves nothing.
 */
public final class ClassFileSieve {
  private final byte[][][] exactByLength; // [length] -> needles of that length
  private final byte[][] prefixes;
  private final byte[][] suffixes;
  private final boolean usable; // false if a needle can't be compared as bytes

  private static final ThreadLocal<int[][]> scratch =
      ThreadLocal.withInitial(() -> new int[2][256]);

  public ClassFileSieve(
      Collection<String> exact, Collection<String> prefixes, Collection<String> suffixes) {
    boolean ok = true;
    int max = 0;
    for (String needle : exact) {
      ok &= isAscii(needle) && !needle.isEmpty();
      max = Math.max(max, needle.length());
    }
    for (String needle : prefixes) {
      ok &= isAscii(needle) && !needle.isEmpty();
    }
    for (String needle : suffixes) {
      ok &= isAscii(needle) && !needle.isEmpty();
    }
    this.usable = ok;
    List<List<byte[]>> byLength = new ArrayList<>();
    for (int i = 0; i <= max; i++) {
      byLength.add(new ArrayList<>());
    }
    for (String needle : exact) {
      if (!needle.isEmpty()) {
        byLength.get(needle.length()).add(needle.getBytes(StandardCharsets.US_ASCII));
      }
    }
    this.exactByLength = new byte[max + 1][][];
    for (int i = 0; i <= max; i++) {
      exactByLength[i] = byLength.get(i).isEmpty() ? null : byLength.get(i).toArray(new byte[0][]);
    }
    this.prefixes = toBytes(prefixes);
    this.suffixes = toBytes(suffixes);
  }

  /**
   * The binary names of the class's direct superclass and interfaces, if its constant pool holds
   * none of the needles; {@code null} if a needle is present or the bytes can't be walked.
   */
  @Nullable
  public List<String> clearSupertypes(byte[] bytes) {
    if (!usable || bytes.length < 10) {
      return null;
    }
    try {
      int count = ((bytes[8] & 0xFF) << 8) | (bytes[9] & 0xFF);
      int[][] arrays = scratch.get();
      if (arrays[0].length < count) {
        arrays[0] = new int[count];
        arrays[1] = new int[count];
      }
      int[] utf8Offset = arrays[0]; // offset of a Utf8 entry's length
      int[] classNameIndex = arrays[1]; // Utf8 index named by a Class entry
      int offset = 10;
      for (int index = 1; index < count; index++) {
        int tag = bytes[offset];
        switch (tag) {
          case 1:
            int length = ((bytes[offset + 1] & 0xFF) << 8) | (bytes[offset + 2] & 0xFF);
            int start = offset + 3;
            utf8Offset[index] = offset + 1;
            if (present(bytes, start, length)) {
              return null;
            }
            offset = start + length;
            break;
          case 7:
            classNameIndex[index] = ((bytes[offset + 1] & 0xFF) << 8) | (bytes[offset + 2] & 0xFF);
            offset += 3;
            break;
          case 3:
          case 4:
          case 9:
          case 10:
          case 11:
          case 12:
          case 17:
          case 18:
            offset += 5;
            break;
          case 5:
          case 6:
            offset += 9;
            index++;
            break;
          case 8:
          case 16:
          case 19:
          case 20:
            offset += 3;
            break;
          case 15:
            offset += 4;
            break;
          default:
            return null; // unknown tag
        }
      }
      offset += 4; // access flags, this class
      List<String> supertypes = new ArrayList<>(4);
      int superIndex = u2(bytes, offset);
      offset += 2;
      if (superIndex != 0) {
        supertypes.add(binaryName(bytes, utf8Offset[classNameIndex[superIndex]]));
      }
      int interfaces = u2(bytes, offset);
      offset += 2;
      for (int i = 0; i < interfaces; i++) {
        supertypes.add(binaryName(bytes, utf8Offset[classNameIndex[u2(bytes, offset)]]));
        offset += 2;
      }
      return supertypes;
    } catch (RuntimeException e) {
      return null; // malformed or truncated
    }
  }

  private boolean present(byte[] bytes, int start, int length) {
    if (length < exactByLength.length) {
      byte[][] candidates = exactByLength[length];
      if (null != candidates) {
        for (byte[] needle : candidates) {
          if (regionMatches(bytes, start, needle)) {
            return true;
          }
        }
      }
    }
    for (byte[] prefix : prefixes) {
      if (prefix.length <= length && regionMatches(bytes, start, prefix)) {
        return true;
      }
    }
    for (byte[] suffix : suffixes) {
      if (suffix.length <= length && regionMatches(bytes, start + length - suffix.length, suffix)) {
        return true;
      }
    }
    return false;
  }

  private static String binaryName(byte[] bytes, int lengthOffset) {
    int length = u2(bytes, lengthOffset);
    char[] chars = new char[length];
    for (int i = 0; i < length; i++) {
      int b = bytes[lengthOffset + 2 + i] & 0xFF;
      if (b >= 0x80) {
        // non-ASCII class name: decode properly
        return new String(
                java.util.Arrays.copyOfRange(bytes, lengthOffset + 2, lengthOffset + 2 + length),
                StandardCharsets.UTF_8)
            .replace('/', '.');
      }
      chars[i] = b == '/' ? '.' : (char) b;
    }
    return new String(chars);
  }

  private static int u2(byte[] bytes, int offset) {
    return ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
  }

  private static boolean regionMatches(byte[] bytes, int start, byte[] needle) {
    for (int i = 0; i < needle.length; i++) {
      if (bytes[start + i] != needle[i]) {
        return false;
      }
    }
    return true;
  }

  private static byte[][] toBytes(Collection<String> needles) {
    byte[][] result = new byte[needles.size()][];
    int i = 0;
    for (String needle : needles) {
      result[i++] = needle.getBytes(StandardCharsets.US_ASCII);
    }
    return result;
  }

  private static boolean isAscii(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == 0 || c > 0x7F) {
        return false;
      }
    }
    return true;
  }
}
