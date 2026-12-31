package datadog.trace.agent.tooling.bytebuddy.matcher;

import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_CLASS_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_DOUBLE_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_DYNAMIC_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_FIELDREF_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_FLOAT_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_INTEGER_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_INTERFACE_METHODREF_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_INVOKE_DYNAMIC_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_LONG_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_METHODREF_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_METHOD_HANDLE_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_METHOD_TYPE_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_MODULE_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_NAME_AND_TYPE_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_PACKAGE_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_STRING_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_UTF8_TAG;
import datadog.trace.util.StringIndex;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * Finds which of a fixed set of needles appear as {@code CONSTANT_Utf8} entries in a class file.
 *
 * <p>A type can declare a method only if the method's name is a Utf8 entry in its constant pool. So
 * a needle that is absent rules the method out exactly; a needle that is present only means it may
 * be declared, since the same entry is used by references to methods of that name.
 *
 * <p>A needle ending in {@link #PREFIX_MARKER} is a prefix, present if any Utf8 entry starts with
 * the rest of it.
 *
 * <p>Scanning walks the constant pool once without allocating: entries other than Utf8 are skipped
 * by their tag, and a Utf8 entry is compared only against exact needles with the same byte length
 * and first byte, and against the prefixes with the same first byte. Needles are expected to be
 * ASCII, for which modified UTF-8 is plain ASCII.
 */
public final class ConstantPoolSieve {
  /**
   * Marks a needle as a prefix.
   */
  public static final char PREFIX_MARKER = '*';
  /**
   * The needles looked for, with each one's id in {@link #idBySlot}.
   */
  private final StringIndex index;
  private final int[] idBySlot;
  private final byte[][] needles;
  private final int maxLength;
  private final byte[][] prefixes;
  /**
   * byLengthAndFirst[length][firstByte] -> ids of the candidate exact needles, or null.
   */
  private final int[][][] byLengthAndFirst;
  /**
   * prefixesByFirst[firstByte] -> indexes into {@link #prefixes}, or null.
   */
  private final int[][] prefixesByFirst = new int[256][];

  public ConstantPoolSieve(Collection<String> names) {
    Set<String> exact = new HashSet<>();
    Set<String> prefixed = new HashSet<>();
    for (String name : names) {
      if (name.isEmpty() || !isAscii(name)) {
        // can't look for it, so callers treat it as present
        continue;
      }
      if (name.charAt(name.length() - 1) == PREFIX_MARKER) {
        if (name.length() > 1) {
          // an empty prefix matches anything, so leave it out
          prefixed.add(name);
        }
      } else {
        exact.add(name);
      }
    }
    // exact needles have ids [0, needles.length); prefixes follow
    String[] byId = new String[exact.size() + prefixed.size()];
    needles = new byte[exact.size()][];
    int max = 0;
    int id = 0;
    for (String name : exact) {
      byId[id] = name;
      needles[id] = name.getBytes(StandardCharsets.US_ASCII);
      max = Math.max(max, needles[id].length);
      id++;
    }
    maxLength = max;

    prefixes = new byte[prefixed.size()][];
    int p = 0;
    for (String name : prefixed) {
      byId[id++] = name;
      prefixes[p++] = name.substring(0, name.length() - 1).getBytes(StandardCharsets.US_ASCII);
    }

    index = StringIndex.of(byId);
    idBySlot = new int[index.numSlots()];
    for (int i = 0; i < byId.length; i++) {
      idBySlot[index.indexOf(byId[i])] = i;
    }

    byLengthAndFirst = new int[maxLength + 1][][];
    for (int n = 0; n < needles.length; n++) {
      int length = needles[n].length;
      if (byLengthAndFirst[length] == null) {
        byLengthAndFirst[length] = new int[256][];
      }
      int[][] byFirst = byLengthAndFirst[length];
      byFirst[needles[n][0] & 0xFF] = append(byFirst[needles[n][0] & 0xFF], n);
    }
    for (int n = 0; n < prefixes.length; n++) {
      prefixesByFirst[prefixes[n][0] & 0xFF] = append(prefixesByFirst[prefixes[n][0] & 0xFF], n);
    }
  }

  private static int[] append(int[] ids, int id) {
    if (ids == null) {
      return new int[] {id};
    }
    int[] grown = Arrays.copyOf(ids, ids.length + 1);
    grown[ids.length] = id;
    return grown;
  }

  /**
   * Number of distinct needles the sieve looks for.
   */
  public int size() {
    return needles.length + prefixes.length;
  }

  /**
   * Id of the given needle, or -1 if the sieve can't look for it (e.g. it is not ASCII). Callers
   * must treat an id of -1 as "may be present".
   */
  public int id(String needle) {
    return index.lookupOrDefault(idBySlot, needle, -1);
  }

  /**
   * A result set sized for every id, so {@link #scan} never grows it; reuse it after clearing.
   */
  public BitSet newResult() {
    return new BitSet(size());
  }

  /**
   * Records in {@code present} the ids of the needles found in the class file's constant pool.
   * Scanning allocates nothing when {@code present} comes from {@link #newResult}.
   *
   * @return {@code true} if the whole constant pool was walked; {@code false} if the bytes don't
   *     start with the class file magic number or the constant pool can't be walked (an unknown tag
   *     or truncated data), in which case callers must treat every needle as present
   */
  public boolean scan(byte[] bytecode, BitSet present) {
    try {
      // magic (u4), minor and major versions (u2 each), then the constant pool count (u2)
      if (bytecode.length < 10
          || (bytecode[0] & 0xFF) != 0xCA
          || (bytecode[1] & 0xFF) != 0xFE
          || (bytecode[2] & 0xFF) != 0xBA
          || (bytecode[3] & 0xFF) != 0xBE) {
        // not a class file
        return false;
      }
      int count = ((bytecode[8] & 0xFF) << 8) | (bytecode[9] & 0xFF);
      int offset = 10;
      for (int cpIndex = 1; cpIndex < count; cpIndex++) {
        int tag = bytecode[offset];
        switch (tag) {
          case CONSTANT_UTF8_TAG:
            int length = ((bytecode[offset + 1] & 0xFF) << 8) | (bytecode[offset + 2] & 0xFF);
            // tag + u2 length, then the bytes
            int start = offset + 3;
            if (length > 0) {
              if (length <= maxLength) {
                int[][] byFirst = byLengthAndFirst[length];
                if (byFirst != null) {
                  int[] candidates = byFirst[bytecode[start] & 0xFF];
                  if (candidates != null) {
                    for (int id : candidates) {
                      if (regionMatches(bytecode, start, needles[id])) {
                        present.set(id);
                      }
                    }
                  }
                }
              }
              int[] prefixCandidates = prefixesByFirst[bytecode[start] & 0xFF];
              if (prefixCandidates != null) {
                for (int p : prefixCandidates) {
                  byte[] prefix = prefixes[p];
                  if (prefix.length <= length && regionMatches(bytecode, start, prefix)) {
                    present.set(needles.length + p);
                  }
                }
              }
            }
            offset = start + length;
            break;
          case CONSTANT_INTEGER_TAG:
          case CONSTANT_FLOAT_TAG:
          case CONSTANT_FIELDREF_TAG:
          case CONSTANT_METHODREF_TAG:
          case CONSTANT_INTERFACE_METHODREF_TAG:
          case CONSTANT_NAME_AND_TYPE_TAG:
          case CONSTANT_DYNAMIC_TAG:
          case CONSTANT_INVOKE_DYNAMIC_TAG:
            // tag + u4 (a 4-byte value, or two u2 indexes)
            offset += 5;
            break;
          case CONSTANT_LONG_TAG:
          case CONSTANT_DOUBLE_TAG:
            // tag + u8
            offset += 9;
            // a long or double takes two constant pool slots
            cpIndex++;
            break;
          case CONSTANT_CLASS_TAG:
          case CONSTANT_STRING_TAG:
          case CONSTANT_METHOD_TYPE_TAG:
          case CONSTANT_MODULE_TAG:
          case CONSTANT_PACKAGE_TAG:
            // tag + u2 index
            offset += 3;
            break;
          case CONSTANT_METHOD_HANDLE_TAG:
            // tag + u1 reference kind + u2 index
            offset += 4;
            break;
          default:
            // unknown tag: can't walk any further
            return false;
        }
      }
      // the last entry must end within the class file
      return offset <= bytecode.length;
    } catch (ArrayIndexOutOfBoundsException e) {
      // truncated class file
      return false;
    }
  }

  private static boolean regionMatches(byte[] bytecode, int start, byte[] needle) {
    for (int i = 0; i < needle.length; i++) {
      if (bytecode[start + i] != needle[i]) {
        return false;
      }
    }
    return true;
  }

  private static boolean isAscii(String name) {
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      if (c == 0 || c > 0x7F) {
        // modified UTF-8 encodes these differently
        return false;
      }
    }
    return true;
  }
}
