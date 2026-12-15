package datadog.trace.agent.tooling.bytebuddy.matcher;

import datadog.trace.agent.tooling.bytebuddy.SharedTypePools;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import net.bytebuddy.description.ByteCodeElement;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Matches a field or method by name, descriptor, access flags, and declared annotations.
 *
 * <ul>
 *   <li>Names are exact, a set of exact names, or have a single {@code *} at the start or end
 *       ({@code "block*"}, {@code "*Async"}). Method names are internal names, so constructors are
 *       {@code "<init>"}.
 *   <li>Method descriptors can be patterns where {@code ?} stands for one whole parameter (or the
 *       return type) and a trailing {@code *} stands for any remaining parameters: {@code "(??)?"}
 *       takes exactly two parameters, {@code "(Ljava/lang/String;*)V"} takes a {@code String} first
 *       and returns {@code void}. Field descriptors are exact.
 *   <li>Annotations are binary names; the member must declare at least one of them.
 * </ul>
 *
 * <p>All member matchers share this one class, so the memoizer's per-member loop stays monomorphic.
 * Cheap checks come first: flags, then name length, then name, then descriptor length, then
 * descriptor, and annotations last.
 */
public final class MemberPattern
    extends ElementMatcher.Junction.ForNonNullValues<ByteCodeElement.Member> {

  private static final int LONG_NAME_BUCKET = 63; // names of 63 or more chars share the last bucket

  private final boolean forMethods;

  private final String[] names; // exact names; null if unconstrained or prefix/suffix
  private final long nameLengthMask; // bit L set when an exact name has length L (or bucket 63)
  private final String[][] namesByLength; // exact names bucketed by length
  private final String prefix;
  private final String suffix;
  private final int minNameLength;

  private final String descriptor; // exact descriptor, or null
  private final String[] parameterTokens; // literal parameter descriptors, null entries are '?'
  private final boolean moreParameters; // trailing '*'
  private final String returnToken; // literal return descriptor, or null for '?'
  private final int minDescriptorLength;

  private final int flagsMask;
  private final int flagsValue;

  private final String[] annotations; // binary names, or null if unconstrained

  private MemberPattern(
      boolean forMethods,
      String[] names,
      String prefix,
      String suffix,
      String descriptorPattern,
      int flagsMask,
      int flagsValue,
      String[] annotations) {
    this.forMethods = forMethods;
    this.names = names;
    this.prefix = prefix;
    this.suffix = suffix;
    this.flagsMask = flagsMask;
    this.flagsValue = flagsValue;
    this.annotations = annotations;

    if (names != null) {
      long mask = 0;
      List<List<String>> buckets = new ArrayList<>();
      for (int i = 0; i <= LONG_NAME_BUCKET; i++) {
        buckets.add(null);
      }
      int shortest = Integer.MAX_VALUE;
      for (String name : names) {
        int bucket = Math.min(name.length(), LONG_NAME_BUCKET);
        mask |= 1L << bucket;
        if (buckets.get(bucket) == null) {
          buckets.set(bucket, new ArrayList<>(1));
        }
        buckets.get(bucket).add(name);
        shortest = Math.min(shortest, name.length());
      }
      String[][] byLength = new String[LONG_NAME_BUCKET + 1][];
      for (int i = 0; i <= LONG_NAME_BUCKET; i++) {
        List<String> bucket = buckets.get(i);
        byLength[i] = bucket == null ? null : bucket.toArray(new String[0]);
      }
      this.nameLengthMask = mask;
      this.namesByLength = byLength;
      this.minNameLength = shortest;
    } else {
      this.nameLengthMask = 0;
      this.namesByLength = null;
      this.minNameLength = prefix != null ? prefix.length() : suffix != null ? suffix.length() : 0;
    }

    if (descriptorPattern == null
        || descriptorPattern.indexOf('?') < 0 && descriptorPattern.indexOf('*') < 0) {
      // exact descriptors aren't parsed, so a typo such as dots for slashes would never match
      assert descriptorPattern == null || wellFormed(forMethods, descriptorPattern)
          : "Malformed descriptor: " + descriptorPattern;
      this.descriptor = descriptorPattern;
      this.parameterTokens = null;
      this.moreParameters = false;
      this.returnToken = null;
      this.minDescriptorLength = 0;
    } else {
      if (!forMethods) {
        throw new IllegalArgumentException("Field descriptors must be exact: " + descriptorPattern);
      }
      this.descriptor = null;
      if (descriptorPattern.charAt(0) != '(') {
        throw new IllegalArgumentException("Not a method descriptor: " + descriptorPattern);
      }
      List<String> tokens = new ArrayList<>();
      boolean more = false;
      int minLength = 2; // '(' and ')'
      int i = 1;
      boolean malformed = false;
      while (descriptorPattern.charAt(i) != ')') {
        char c = descriptorPattern.charAt(i);
        if (more) {
          throw new IllegalArgumentException(
              "'*' must be the last parameter: " + descriptorPattern);
        }
        if (c == '?') {
          tokens.add(null);
          minLength += 1;
          i++;
        } else if (c == '*') {
          more = true;
          i++;
        } else {
          int end = typeEnd(descriptorPattern, i);
          if (end < 0) {
            malformed = true;
            break;
          }
          tokens.add(descriptorPattern.substring(i, end));
          minLength += end - i;
          i = end;
        }
      }
      if (malformed) {
        assert false : "Malformed descriptor pattern: " + descriptorPattern;
        // with assertions off: no descriptor is long enough to match
        this.parameterTokens = new String[0];
        this.moreParameters = false;
        this.returnToken = null;
        this.minDescriptorLength = Integer.MAX_VALUE;
        return;
      }
      String ret = descriptorPattern.substring(i + 1);
      if (ret.isEmpty() || ret.equals("*")) {
        throw new IllegalArgumentException("Missing return type: " + descriptorPattern);
      }
      // the structure is checked above; this checks the literal types in it
      assert wellFormed(true, descriptorPattern)
          : "Malformed descriptor pattern: " + descriptorPattern;
      this.parameterTokens = tokens.toArray(new String[0]);
      this.moreParameters = more;
      this.returnToken = ret.equals("?") ? null : ret;
      this.minDescriptorLength = minLength + (this.returnToken == null ? 1 : ret.length());
    }
  }

  /** A method with the given name, which may start or end with {@code *}. */
  public static MemberPattern method(String name) {
    return forName(true, name, null);
  }

  /** A method with the given name and descriptor pattern. */
  public static MemberPattern method(String name, String descriptorPattern) {
    return forName(true, name, descriptorPattern);
  }

  /** A method with any of the given exact names. */
  public static MemberPattern methodNamed(String... names) {
    for (String name : names) {
      if (name.indexOf('*') >= 0) {
        throw new IllegalArgumentException("Name sets are exact: " + name);
      }
    }
    return new MemberPattern(true, names.clone(), null, null, null, 0, 0, null);
  }

  /**
   * A method declaring any of the given annotations (binary names). The annotations are registered
   * as annotations of interest, so outlines record them.
   */
  public static MemberPattern methodAnnotatedWith(String... annotations) {
    SharedTypePools.annotationsOfInterest(Arrays.asList(annotations));
    return new MemberPattern(true, null, null, null, null, 0, 0, annotations.clone());
  }

  /** As {@link #methodAnnotatedWith(String...)}, for a collection of annotation names. */
  public static MemberPattern methodAnnotatedWith(Collection<String> annotations) {
    return methodAnnotatedWith(annotations.toArray(new String[0]));
  }

  /** A field with the given name, which may start or end with {@code *}. */
  public static MemberPattern field(String name) {
    return forName(false, name, null);
  }

  /** A field with the given name and exact descriptor. */
  public static MemberPattern field(String name, String descriptor) {
    return forName(false, name, descriptor);
  }

  private static MemberPattern forName(boolean forMethods, String name, String descriptorPattern) {
    int star = name.indexOf('*');
    if (star < 0) {
      return new MemberPattern(
          forMethods, new String[] {name}, null, null, descriptorPattern, 0, 0, null);
    }
    if (star != name.lastIndexOf('*')) {
      throw new IllegalArgumentException("At most one '*' is supported: " + name);
    }
    if (name.length() == 1) {
      return new MemberPattern(forMethods, null, null, null, descriptorPattern, 0, 0, null);
    }
    if (star == name.length() - 1) {
      return new MemberPattern(
          forMethods, null, name.substring(0, star), null, descriptorPattern, 0, 0, null);
    }
    if (star == 0) {
      return new MemberPattern(
          forMethods, null, null, name.substring(1), descriptorPattern, 0, 0, null);
    }
    throw new IllegalArgumentException("'*' must be at the start or end: " + name);
  }

  /**
   * Also requires the access flags selected by {@code mask} to equal {@code value}, in addition to
   * any flags already required.
   *
   * @throws IllegalArgumentException if a flag is already required with the opposite value
   */
  public MemberPattern withFlags(int mask, int value) {
    int overlap = flagsMask & mask;
    if ((flagsValue & overlap) != (value & overlap)) {
      throw new IllegalArgumentException("contradictory access flags for " + this);
    }
    return new MemberPattern(
        forMethods,
        names,
        prefix,
        suffix,
        descriptor != null ? descriptor : descriptorPattern(),
        flagsMask | mask,
        flagsValue | (value & mask),
        annotations);
  }

  /** Also requires the member to be non-static. */
  public MemberPattern notStatic() {
    return withFlags(0x0008, 0);
  }

  // anchors used for indexing; a member can only match if its name satisfies them

  /** Exact names this pattern can match, or null if its name isn't exact. */
  public String[] exactNames() {
    return names == null ? null : names.clone();
  }

  public String namePrefix() {
    return prefix;
  }

  public String nameSuffix() {
    return suffix;
  }

  /** True when the member must declare at least one annotation to match. */
  public boolean requiresAnnotations() {
    return annotations != null;
  }

  @Override
  protected boolean doMatch(ByteCodeElement.Member target) {
    if (forMethods != (target instanceof MethodDescription)) {
      return false;
    }
    if ((target.getModifiers() & flagsMask) != flagsValue) {
      return false;
    }
    if (!matchesName(target.getInternalName())) {
      return false;
    }
    if (!matchesDescriptor(target.getDescriptor())) {
      return false;
    }
    return annotations == null || declaresAnnotation(target);
  }

  boolean matchesName(String name) {
    int length = name.length();
    if (length < minNameLength) {
      return false;
    }
    if (namesByLength != null) {
      int bucket = Math.min(length, LONG_NAME_BUCKET);
      if ((nameLengthMask & (1L << bucket)) == 0) {
        return false;
      }
      for (String candidate : namesByLength[bucket]) {
        if (candidate.equals(name)) {
          return true;
        }
      }
      return false;
    }
    if (prefix != null) {
      return name.startsWith(prefix);
    }
    if (suffix != null) {
      return name.endsWith(suffix);
    }
    return true;
  }

  boolean matchesDescriptor(String desc) {
    if (descriptor != null) {
      return descriptor.equals(desc);
    }
    if (parameterTokens == null) {
      return true;
    }
    if (desc.length() < minDescriptorLength) {
      return false;
    }
    int i = 1; // after '('
    for (String token : parameterTokens) {
      if (desc.charAt(i) == ')') {
        return false;
      }
      int end = typeEnd(desc, i);
      if (end < 0) {
        return false; // malformed: the JVM will reject the class anyway
      }
      if (token != null && (end - i != token.length() || !desc.startsWith(token, i))) {
        return false;
      }
      i = end;
    }
    if (moreParameters) {
      while (desc.charAt(i) != ')') {
        i = typeEnd(desc, i);
        if (i < 0) {
          return false;
        }
      }
    } else if (desc.charAt(i) != ')') {
      return false;
    }
    i++; // after ')'
    return returnToken == null
        || desc.length() - i == returnToken.length() && desc.startsWith(returnToken, i);
  }

  private boolean declaresAnnotation(ByteCodeElement.Member target) {
    for (AnnotationDescription annotation : target.getDeclaredAnnotations()) {
      String name = annotation.getAnnotationType().getName();
      for (String wanted : annotations) {
        if (wanted.equals(name)) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Index just past the type descriptor starting at {@code i}, or -1 when an object type has no
   * closing {@code ;}.
   */
  /** Whether this pattern matches methods; otherwise it matches fields. */
  public boolean isForMethods() {
    return forMethods;
  }

  /**
   * Whether {@code pattern} is a well-formed descriptor or descriptor pattern: a field type, or a
   * method descriptor whose parameters may be {@code ?} or a trailing {@code *} and whose return
   * may be {@code ?}. Catches typos such as dots for slashes, which would otherwise never match.
   */
  static boolean wellFormed(boolean forMethods, String pattern) {
    if (!forMethods) {
      return typeLength(pattern, 0, false) == pattern.length();
    }
    if (pattern.isEmpty() || pattern.charAt(0) != '(') {
      return false;
    }
    int i = 1;
    while (i < pattern.length() && pattern.charAt(i) != ')') {
      char c = pattern.charAt(i);
      if (c == '?') {
        i++;
      } else if (c == '*') {
        i++;
        if (i >= pattern.length() || pattern.charAt(i) != ')') {
          return false; // '*' must be the last parameter
        }
      } else {
        int end = typeLength(pattern, i, false);
        if (end < 0) {
          return false;
        }
        i = end;
      }
    }
    if (i >= pattern.length()) {
      return false; // no ')'
    }
    String ret = pattern.substring(i + 1);
    return ret.equals("?") || typeLength(ret, 0, true) == ret.length();
  }

  /**
   * The index just past the type descriptor starting at {@code i}, or -1 if there isn't a
   * well-formed one: array dimensions, then a primitive, {@code V} where allowed, or {@code
   * L<internal name>;} with slashes, not dots.
   */
  private static int typeLength(String desc, int i, boolean allowVoid) {
    int start = i;
    while (i < desc.length() && desc.charAt(i) == '[') {
      i++;
    }
    if (i >= desc.length()) {
      return -1;
    }
    char c = desc.charAt(i);
    if ("ZBCSIJFD".indexOf(c) >= 0 || (c == 'V' && allowVoid && i == start)) {
      return i + 1;
    }
    if (c != 'L') {
      return -1;
    }
    int end = desc.indexOf(';', i);
    if (end <= i + 1) {
      return -1;
    }
    for (int j = i + 1; j < end; j++) {
      if (desc.charAt(j) == '.') {
        return -1;
      }
    }
    return end + 1;
  }

  private static int typeEnd(String desc, int i) {
    while (desc.charAt(i) == '[') {
      i++;
    }
    if (desc.charAt(i) != 'L') {
      return i + 1;
    }
    // without the -1, a missing ';' would make end 0 and send a trailing '*' back to the start
    int end = desc.indexOf(';', i);
    return end < 0 ? -1 : end + 1;
  }

  private String descriptorPattern() {
    if (parameterTokens == null) {
      return null;
    }
    StringBuilder buf = new StringBuilder("(");
    for (String token : parameterTokens) {
      buf.append(token == null ? "?" : token);
    }
    if (moreParameters) {
      buf.append('*');
    }
    return buf.append(')').append(returnToken == null ? "?" : returnToken).toString();
  }

  @Override
  public String toString() {
    StringBuilder buf = new StringBuilder(forMethods ? "method(" : "field(");
    if (names != null) {
      buf.append(names.length == 1 ? names[0] : Arrays.toString(names));
    } else if (prefix != null) {
      buf.append(prefix).append('*');
    } else if (suffix != null) {
      buf.append('*').append(suffix);
    } else {
      buf.append('*');
    }
    String desc = descriptor != null ? descriptor : descriptorPattern();
    if (desc != null) {
      buf.append(", ").append(desc);
    }
    if (0 != flagsMask) {
      buf.append(", flags ").append(flagsMask).append('=').append(flagsValue);
    }
    if (annotations != null) {
      buf.append(", @").append(Arrays.toString(annotations));
    }
    return buf.append(')').toString();
  }
}
