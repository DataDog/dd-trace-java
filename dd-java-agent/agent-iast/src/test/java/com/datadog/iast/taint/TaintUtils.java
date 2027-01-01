package com.datadog.iast.taint;

import static datadog.trace.api.iast.SourceTypes.NONE;
import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import datadog.trace.api.iast.Taintable;
import java.util.ArrayList;
import java.util.List;

/**
 * Helpers to build and render tainted values using the {@code ==>tainted<==} notation, where each
 * marked section becomes a tainted range.
 */
public final class TaintUtils {
  public static final String OPEN_MARK = "==>";
  public static final String CLOSE_MARK = "<==";

  private TaintUtils() {
  }

  /**
   * Renders {@code s} with each range surrounded by the open and close marks.
   */
  public static String taintFormat(final String s, final Range[] ranges) {
    if (ranges == null || ranges.length == 0) {
      return s;
    }
    if (s == null || s.isEmpty()) {
      return s;
    }
    int pos = 0;
    StringBuilder result = new StringBuilder();
    for (Range current : ranges) {
      if (current.getStart() > pos) {
        result.append(s, pos, current.getStart());
        pos = current.getStart();
      }
      result.append(OPEN_MARK);
      result.append(s, current.getStart(), current.getStart() + current.getLength());
      result.append(CLOSE_MARK);
      pos = current.getStart() + current.getLength();
    }
    if (pos < s.length()) {
      result.append(s, pos, s.length());
    }
    return result.toString();
  }

  public static Range[] fromTaintFormat(final String s) {
    return fromTaintFormat(s, NOT_MARKED);
  }

  /**
   * Parses the marked sections of {@code s} as ranges with the given mark.
   */
  public static Range[] fromTaintFormat(final String s, final int mark) {
    if (s == null || s.isEmpty()) {
      return null;
    }
    List<Range> ranges = new ArrayList<>();
    int pos = 0;
    for (int index = 0; index < s.length(); index++) {
      if (s.startsWith(OPEN_MARK, index)) {
        int upTo = s.indexOf(CLOSE_MARK, index + OPEN_MARK.length());
        assertTrue(upTo > index + OPEN_MARK.length());
        int start = pos;
        int length = (upTo - index) - OPEN_MARK.length();
        assertTrue(length >= 0);
        int from = index + OPEN_MARK.length();
        String value = s.substring(from, from + length);
        ranges.add(new Range(start, length, new Source(NONE, null, value), mark));
        pos += length;
        index += OPEN_MARK.length() + length + CLOSE_MARK.length() - 1;
      } else {
        pos++;
      }
    }
    return ranges.isEmpty() ? null : ranges.toArray(new Range[0]);
  }

  /**
   * Removes the marks from {@code s}, always returning a new string instance.
   */
  public static String getStringFromTaintFormat(final String s) {
    if (s == null) {
      return null;
    }
    // a new instance is required so that tainting it does not affect interned literals
    return new String(s.replace(OPEN_MARK, "").replace(CLOSE_MARK, ""));
  }

  public static String getStringFromTaintFormat(final Appendable appendable) {
    if (appendable == null) {
      return null;
    }
    return getStringFromTaintFormat(appendable.toString());
  }

  public static TaintedObject getTaintedObject(final TaintedObjects tos, final Object target) {
    if (target instanceof Taintable) {
      Source source = (Source) ((Taintable) target).$$DD$getSource();
      return source == null ? null : new TaintedObject(target, Ranges.forObject(source));
    }
    return tos.get(target);
  }

  @SuppressWarnings("unchecked")
  public static <E> E taint(final TaintedObjects tos, final E value) {
    if (value instanceof String) {
      return (E) addFromTaintFormat(tos, (String) value);
    }
    tos.taint(value, Ranges.forObject(new Source(NONE, null, null)));
    return value;
  }

  public static TaintedObject taintObject(
      final TaintedObjects tos,
      final Object target,
      final Source source
  ) {
    return taintObject(tos, target, source, NOT_MARKED);
  }

  public static TaintedObject taintObject(
      final TaintedObjects tos,
      final Object target,
      final Source source,
      final int mark
  ) {
    if (target instanceof Taintable) {
      ((Taintable) target).$$DD$setSource(source);
    } else if (target instanceof CharSequence) {
      tos.taint(target, Ranges.forCharSequence((CharSequence) target, source, mark));
    } else {
      tos.taint(target, Ranges.forObject(source, mark));
    }
    return getTaintedObject(tos, target);
  }

  public static String addFromTaintFormat(final TaintedObjects tos, final String s) {
    return addFromTaintFormat(tos, s, NOT_MARKED);
  }

  /**
   * Taints the unmarked version of {@code s} with the marked ranges and returns it.
   */
  public static String addFromTaintFormat(final TaintedObjects tos, final String s, final int mark) {
    Range[] ranges = fromTaintFormat(s, mark);
    if (ranges == null || ranges.length == 0) {
      return s;
    }
    String resultString = getStringFromTaintFormat(s);
    tos.taint(resultString, ranges);
    return resultString;
  }

  public static Appendable addFromTaintFormat(final TaintedObjects tos, final Appendable sb) {
    // TODO: remove once all Groovy callers are migrated: Groovy callers passing null may resolve
    // to this overload, so behave like the String one
    if (sb == null) {
      return null;
    }
    String s = sb.toString();
    Range[] ranges = fromTaintFormat(s);
    if (ranges == null || ranges.length == 0) {
      return sb;
    }
    Appendable result;
    if (sb instanceof StringBuffer) {
      result = new StringBuffer(getStringFromTaintFormat(s));
    } else {
      result = new StringBuilder(getStringFromTaintFormat(s));
    }
    tos.taint(result, ranges);
    return result;
  }

  public static Range toRange(String string, List<Integer> startAndLength) {
    return toRange(string, startAndLength.get(0), startAndLength.get(1));
  }

  public static Range toRange(String string, int start, int length) {
    String value = string.substring(start, start + length);
    return new Range(start, length, new Source(NONE, null, value), NOT_MARKED);
  }

  public static Range[] toRanges(String string, List<List<Integer>> startsAndLengths) {
    if (startsAndLengths == null) {
      return null;
    }
    Range[] ranges = new Range[startsAndLengths.size()];
    for (int index = 0; index < ranges.length; index++) {
      ranges[index] = toRange(string, startsAndLengths.get(index));
    }
    return ranges;
  }
}
