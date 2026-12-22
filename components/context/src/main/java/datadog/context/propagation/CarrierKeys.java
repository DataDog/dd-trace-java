package datadog.context.propagation;

import static java.util.Arrays.asList;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The carrier keys a propagator reads on extraction: exact names and name prefixes, matched
 * ignoring ASCII case, as propagators compare header names. A carrier visitor that can skip a key
 * cheaply, before decoding its value, uses this to skip keys no propagator reads (see {@link
 * CarrierVisitor#forEachKeyValue(Object, CarrierKeys, java.util.function.BiConsumer)}).
 *
 * <p>{@link #all()} means "any key": a propagator that doesn't declare its keys reads them all, and
 * any union containing it does too. Declaring a smaller set than a propagator reads silently drops
 * the keys left out, so a propagator that can't enumerate them stays on {@code all()}.
 *
 * <p>Immutable.
 */
public final class CarrierKeys {
  private static final CarrierKeys ALL =
      new CarrierKeys(true, new String[0][], new byte[0][][], new HeaderSchema[0][], new String[0]);
  private static final CarrierKeys NONE =
      new CarrierKeys(
          false, new String[0][], new byte[0][][], new HeaderSchema[0][], new String[0]);

  private final boolean all;

  /** Lower-cased exact names, indexed by length. */
  private final String[][] namesByLength;

  /** Each name's lower-case ASCII bytes (null if it isn't ASCII), parallel to the names. */
  private final byte[][][] asciiByLength;

  /** Each name's {@link HeaderSchema} constant, or null, parallel to {@link #namesByLength}. */
  private final HeaderSchema[][] headersByLength;

  /** Lower-cased prefixes. */
  private final String[] prefixes;

  /** Whether any name or prefix has a char outside ASCII, which byte matching can't find. */
  private final boolean nonAscii;

  /**
   * For {@link Builder}: a nested class calling the private constructor would make the compiler add
   * a package-private synthetic one.
   */
  private static CarrierKeys create(
      String[][] namesByLength,
      byte[][][] asciiByLength,
      HeaderSchema[][] headersByLength,
      String[] prefixes) {
    return new CarrierKeys(false, namesByLength, asciiByLength, headersByLength, prefixes);
  }

  private CarrierKeys(
      boolean all,
      String[][] namesByLength,
      byte[][][] asciiByLength,
      HeaderSchema[][] headersByLength,
      String[] prefixes) {
    this.all = all;
    this.namesByLength = namesByLength;
    this.asciiByLength = asciiByLength;
    this.headersByLength = headersByLength;
    this.prefixes = prefixes;
    this.nonAscii = anyNonAscii(asciiByLength, prefixes);
  }

  private static boolean anyNonAscii(byte[][][] asciiByLength, String[] prefixes) {
    for (byte[][] ascii : asciiByLength) {
      if (ascii != null) {
        for (byte[] bytes : ascii) {
          if (bytes == null) {
            return true;
          }
        }
      }
    }
    for (String prefix : prefixes) {
      for (int i = 0; i < prefix.length(); i++) {
        if (prefix.charAt(i) > 0x7f) {
          return true;
        }
      }
    }
    return false;
  }

  /** Every key. */
  public static CarrierKeys all() {
    return ALL;
  }

  /** No key. */
  public static CarrierKeys none() {
    return NONE;
  }

  /** Exactly these names. */
  public static CarrierKeys of(String... names) {
    return builder().names(asList(names)).build();
  }

  /** Exactly these headers. */
  public static CarrierKeys of(HeaderSchema... headers) {
    Builder builder = builder();
    for (HeaderSchema header : headers) {
      builder.header(header);
    }
    return builder.build();
  }

  public static Builder builder() {
    return new Builder();
  }

  /**
   * Whether a name or prefix has a char outside ASCII. {@link #nameAscii} and {@link
   * #hasPrefixAscii} never match those, so a carrier matching key bytes must decode a key they
   * don't match before skipping it.
   */
  public boolean hasNonAscii() {
    return nonAscii;
  }

  /** Whether this is {@link #all()}. */
  public boolean isAll() {
    return all;
  }

  /** Whether {@code key} is one of the names, or starts with one of the prefixes, ignoring case. */
  public boolean contains(String key) {
    if (all) {
      return true;
    }
    if (matches(key)) {
      return true;
    }
    // Lower-casing lengthens U+0130 (to "i\u0307"), the one char it does, so such a key can match a
    // lower-cased name of another length; that name is non-ASCII, so ASCII-only keys skip this.
    return nonAscii && key.indexOf('\u0130') >= 0 && matches(key.toLowerCase(Locale.ROOT));
  }

  private boolean matches(String key) {
    if (nameIndex(key) >= 0) {
      return true;
    }
    int length = key.length();
    boolean upperCase = hasUpperCase(key);
    for (String prefix : prefixes) {
      if (prefix.length() <= length
          && (key.startsWith(prefix)
              || (upperCase && key.regionMatches(true, 0, prefix, 0, prefix.length())))) {
        return true;
      }
    }
    return false;
  }

  /**
   * {@link #contains(String)} for a key given as the ASCII bytes between {@code key}'s position and
   * limit, without decoding it. Reads only; the buffer's position is left as it is. Only ASCII
   * names and prefixes match, so a key matches a name only if it is all ASCII, but the rest of a
   * key after a matched prefix may hold any bytes.
   */
  public boolean containsAscii(ByteBuffer key) {
    return all || nameAscii(key) != null || hasPrefixAscii(key);
  }

  /**
   * The declared name (lower-cased) that the ASCII bytes between {@code key}'s position and limit
   * spell, ignoring case, or null if they spell none; prefixes aren't considered. Lets a carrier
   * that matched a key's bytes use the name as the key without decoding it. Reads only.
   */
  public String nameAscii(ByteBuffer key) {
    int index = indexAscii(key);
    return index < 0 ? null : namesByLength[key.remaining()][index];
  }

  /**
   * The {@link HeaderSchema} constant of the declared name that the ASCII bytes between {@code
   * key}'s position and limit spell, ignoring case; null if they spell no declared name, or one
   * with no constant (such as a configured header tag). Reads only.
   */
  public HeaderSchema headerAscii(ByteBuffer key) {
    int index = indexAscii(key);
    return index < 0 ? null : headersByLength[key.remaining()][index];
  }

  /**
   * The {@link HeaderSchema} constant of the declared name {@code key} is, ignoring case; null if
   * it's no declared name, or one with no constant.
   */
  public HeaderSchema header(String key) {
    int index = nameIndex(key);
    return index < 0 ? null : headersByLength[key.length()][index];
  }

  /**
   * The index, among the names of its length, of the name {@code key} is ignoring case, or -1. Keys
   * are almost always lower case already (the declared name itself, or a decoded copy of it), so
   * they're compared exactly first; the case-insensitive pass runs only for a key with an
   * upper-case character at all. Most keys a carrier offers are no declared name, and comparing
   * those ignoring case against every name of the same length was the bulk of the matching cost.
   */
  private int nameIndex(String key) {
    int length = key.length();
    if (length >= namesByLength.length) {
      return -1;
    }
    String[] names = namesByLength[length];
    if (names == null) {
      return -1;
    }
    for (int i = 0; i < names.length; i++) {
      if (names[i].equals(key)) {
        return i;
      }
    }
    if (!hasUpperCase(key)) {
      return -1;
    }
    for (int i = 0; i < names.length; i++) {
      if (names[i].regionMatches(true, 0, key, 0, length)) {
        return i;
      }
    }
    return -1;
  }

  /** Whether {@code s} may need case folding: an ASCII upper-case char, or any non-ASCII char. */
  private static boolean hasUpperCase(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if ((c >= 'A' && c <= 'Z') || c >= 0x80) {
        return true;
      }
    }
    return false;
  }

  /** The index, among the names of its length, of the name {@code key}'s bytes spell, or -1. */
  private int indexAscii(ByteBuffer key) {
    int length = key.remaining();
    if (length >= namesByLength.length) {
      return -1;
    }
    String[] names = namesByLength[length];
    if (names == null) {
      return -1;
    }
    int start = key.position();
    if (key.hasArray()) {
      // Keys are almost always lower case already: compare the backing array's bytes exactly
      // first, and only compare ignoring case if the key has an upper-case byte at all
      byte[] bytes = key.array();
      int offset = key.arrayOffset() + start;
      byte[][] asciiNames = asciiByLength[length];
      for (int i = 0; i < names.length; i++) {
        if (bytesEqual(bytes, offset, asciiNames[i], length)) {
          return i;
        }
      }
      if (!hasUpperCase(bytes, offset, length)) {
        return -1;
      }
    }
    for (int i = 0; i < names.length; i++) {
      if (asciiMatches(key, start, names[i], length)) {
        return i;
      }
    }
    return -1;
  }

  /** Whether {@code length} bytes from {@code offset} are {@code expected}'s (null: never). */
  private static boolean bytesEqual(byte[] bytes, int offset, byte[] expected, int length) {
    if (expected == null) {
      return false;
    }
    for (int i = 0; i < length; i++) {
      if (bytes[offset + i] != expected[i]) {
        return false;
      }
    }
    return true;
  }

  private static boolean hasUpperCase(byte[] bytes, int offset, int length) {
    for (int i = offset, end = offset + length; i < end; i++) {
      byte b = bytes[i];
      if (b >= 'A' && b <= 'Z') {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether the bytes between {@code key}'s position and limit start with a prefix, ignoring ASCII
   * case. Only the prefix's bytes are compared, so they must be ASCII; the rest of the key may hold
   * any bytes.
   */
  public boolean hasPrefixAscii(ByteBuffer key) {
    int start = key.position();
    int length = key.remaining();
    for (String prefix : prefixes) {
      if (prefix.length() <= length && asciiMatches(key, start, prefix, prefix.length())) {
        return true;
      }
    }
    return false;
  }

  /** Whether {@code length} bytes from {@code start} spell {@code lowerCase}'s first chars. */
  private static boolean asciiMatches(ByteBuffer key, int start, String lowerCase, int length) {
    for (int i = 0; i < length; i++) {
      int b = key.get(start + i);
      if (b >= 'A' && b <= 'Z') {
        b += 'a' - 'A';
      }
      if (b != lowerCase.charAt(i)) {
        return false;
      }
    }
    return true;
  }

  /** The keys in this set or in {@code other}. */
  public CarrierKeys union(CarrierKeys other) {
    if (all || other.isNone()) {
      return this;
    }
    if (other.all || isNone()) {
      return other;
    }
    return builder().addAll(this).addAll(other).build();
  }

  private boolean isNone() {
    return !all && namesByLength.length == 0 && prefixes.length == 0;
  }

  @Override
  public String toString() {
    if (all) {
      return "CarrierKeys{all}";
    }
    List<String> names = new ArrayList<>();
    for (String[] sameLength : namesByLength) {
      if (sameLength != null) {
        names.addAll(asList(sameLength));
      }
    }
    return "CarrierKeys{names=" + names + ", prefixes=" + Arrays.toString(prefixes) + "}";
  }

  /** Builds a {@link CarrierKeys}. Null and empty names and prefixes are ignored. */
  public static final class Builder {
    private final Set<String> names = new LinkedHashSet<>();
    private final Set<String> prefixes = new LinkedHashSet<>();
    private boolean all;

    private Builder() {}

    /** Adds {@code header}'s name, which then matches as that constant. */
    public Builder header(HeaderSchema header) {
      names.add(header.headerName);
      return this;
    }

    public Builder name(String name) {
      if (name != null && !name.isEmpty()) {
        names.add(name.toLowerCase(Locale.ROOT));
      }
      return this;
    }

    public Builder names(Collection<String> names) {
      for (String name : names) {
        name(name);
      }
      return this;
    }

    public Builder prefix(String prefix) {
      if (prefix != null && !prefix.isEmpty()) {
        prefixes.add(prefix.toLowerCase(Locale.ROOT));
      }
      return this;
    }

    /** Adds {@code keys}; adding {@link #all()} makes the result {@code all()}. */
    public Builder addAll(CarrierKeys keys) {
      if (keys.all) {
        all = true;
        return this;
      }
      for (String[] sameLength : keys.namesByLength) {
        if (sameLength != null) {
          names.addAll(asList(sameLength));
        }
      }
      prefixes.addAll(asList(keys.prefixes));
      return this;
    }

    public CarrierKeys build() {
      if (all) {
        return ALL;
      }
      if (names.isEmpty() && prefixes.isEmpty()) {
        return NONE;
      }
      int maxLength = 0;
      for (String name : names) {
        maxLength = Math.max(maxLength, name.length());
      }
      List<List<String>> grouped = new ArrayList<>();
      for (int i = 0; i <= maxLength; i++) {
        grouped.add(null);
      }
      for (String name : names) {
        List<String> sameLength = grouped.get(name.length());
        if (sameLength == null) {
          sameLength = new ArrayList<>();
          grouped.set(name.length(), sameLength);
        }
        sameLength.add(name);
      }
      String[][] namesByLength = new String[names.isEmpty() ? 0 : maxLength + 1][];
      HeaderSchema[][] headersByLength = new HeaderSchema[namesByLength.length][];
      for (int i = 0; i < namesByLength.length; i++) {
        List<String> sameLength = grouped.get(i);
        if (sameLength != null) {
          namesByLength[i] = sameLength.toArray(new String[0]);
          headersByLength[i] = new HeaderSchema[namesByLength[i].length];
          for (int j = 0; j < namesByLength[i].length; j++) {
            // any declared name that is a known header matches as its constant
            headersByLength[i][j] = HeaderSchema.forName(namesByLength[i][j]);
          }
        }
      }
      byte[][][] asciiByLength = new byte[namesByLength.length][][];
      for (int i = 0; i < namesByLength.length; i++) {
        if (namesByLength[i] != null) {
          asciiByLength[i] = new byte[namesByLength[i].length][];
          for (int j = 0; j < namesByLength[i].length; j++) {
            asciiByLength[i][j] = asciiBytes(namesByLength[i][j]);
          }
        }
      }
      return create(namesByLength, asciiByLength, headersByLength, prefixes.toArray(new String[0]));
    }

    /** {@code name}'s ASCII bytes, or null if it has a char outside ASCII. */
    private static byte[] asciiBytes(String name) {
      byte[] bytes = new byte[name.length()];
      for (int i = 0; i < bytes.length; i++) {
        char c = name.charAt(i);
        if (c > 0x7f) {
          return null;
        }
        bytes[i] = (byte) c;
      }
      return bytes;
    }
  }
}
