package datadog.config.internal;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.unmodifiableList;
import static java.util.Locale.ROOT;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * Parses raw configuration values. Invalid values throw an {@link IllegalArgumentException} whose
 * message says what is wrong, so callers decide how to report them.
 */
public final class ValueParsing {
  private ValueParsing() {}

  /**
   * Parses a boolean: {@code true} or {@code false} in any case, {@code 1} or {@code 0}.
   *
   * @param value the raw value
   * @return the boolean
   * @throws IllegalArgumentException if the value is none of the accepted spellings, surrounding
   *     whitespace included
   */
  public static boolean parseBoolean(String value) {
    if ("1".equals(value) || "true".equalsIgnoreCase(value)) {
      return true;
    }
    if ("0".equals(value) || "false".equalsIgnoreCase(value)) {
      return false;
    }
    throw new IllegalArgumentException("Invalid boolean value: " + value);
  }

  /**
   * Parses an enum constant, ignoring case, with {@code /} read as {@code _}.
   *
   * @param type the enum type
   * @param value the raw value
   * @param <E> the enum type
   * @return the enum constant
   * @throws IllegalArgumentException if the enum type has no such constant
   */
  public static <E extends Enum<E>> E parseEnum(Class<E> type, String value) {
    return Enum.valueOf(type, value.replace('/', '_').toUpperCase(ROOT));
  }

  /**
   * Parses a list of items, each item trimmed. Empty items are kept.
   *
   * @param value the raw value, or {@code null}
   * @param separator the separator between items
   * @return the unmodifiable list of items, empty if the value is {@code null} or blank
   */
  public static List<String> parseList(@Nullable String value, char separator) {
    String trimmed = trim(value);
    if (trimmed.isEmpty()) {
      return emptyList();
    }
    List<String> items = new ArrayList<>();
    int start = 0;
    for (int end = trimmed.indexOf(separator); end != -1; end = trimmed.indexOf(separator, start)) {
      items.add(trimmed.substring(start, end).trim());
      start = end + 1;
    }
    items.add(trimmed.substring(start).trim());
    return unmodifiableList(items);
  }

  /**
   * Parses a map of {@code key<separator>value} entries, separated by commas or by spaces, such as
   * {@code key1:value1,key2:value2}. Entries with an empty key or value are dropped, and the last
   * value of a key wins.
   *
   * @param value the raw value, or {@code null}
   * @param keyValueSeparator the separator between a key and its value
   * @return a new map, or an empty map if the value is {@code null} or blank
   * @throws IllegalArgumentException if the value does not have the map format
   */
  public static Map<String, String> parseMap(@Nullable String value, char keyValueSeparator) {
    String trimmed = trim(value);
    if (trimmed.isEmpty()) {
      return emptyMap();
    }
    Map<String, String> map = new HashMap<>();
    loadMap(map, trimmed, keyValueSeparator);
    return map;
  }

  /**
   * Parses a map like {@link #parseMap(String, char)} with {@code :} between keys and values, and
   * keeps the order of the entries.
   *
   * @param value the raw value, or {@code null}
   * @return a new map in entry order, or an empty map if the value is {@code null} or blank
   * @throws IllegalArgumentException if the value does not have the map format
   */
  public static Map<String, String> parseOrderedMap(@Nullable String value) {
    String trimmed = trim(value);
    if (trimmed.isEmpty()) {
      return emptyMap();
    }
    Map<String, String> map = new LinkedHashMap<>();
    loadMap(map, trimmed, ':');
    return map;
  }

  /**
   * Parses a mixed map that can have both key value pairs, and also keys only, that will get values
   * on the form "defaultPrefix.key". For keys without a value, the corresponding value will be
   * normalized by converting the key to lower case and replacing all non alphanumeric characters,
   * except '_', '-', '/' with '_'.
   *
   * <p>The allowed format is "(key:value|key)([ ,](key:value|key))*", where you have to choose
   * between ',' or ' ' as the separator.
   *
   * @param value the raw value, or {@code null}
   * @param defaultPrefix the prefix of the values of key only items, or {@code null} for none
   * @param lowercaseKeys whether the keys are converted to lower case
   * @return a new map, or an empty map if the value is {@code null} or blank
   * @throws IllegalArgumentException if the value does not have the format above
   */
  public static Map<String, String> parseMapWithOptionalMappings(
      @Nullable String value, @Nullable String defaultPrefix, boolean lowercaseKeys) {
    String trimmed = trim(value);
    if (trimmed.isEmpty()) {
      return emptyMap();
    }
    Map<String, String> map = new HashMap<>();
    loadMapWithOptionalMapping(map, trimmed, defaultPrefix, lowercaseKeys);
    return map;
  }

  /**
   * Parses comma-separated integers and integer ranges of up to three digits, such as {@code
   * 400-403,405,410-499}. Whitespace is ignored and range bounds may be in any order.
   *
   * @param value the raw value
   * @return a new set with a bit for each integer
   * @throws NumberFormatException if the value does not have the format above
   */
  public static BitSet parseIntegerRangeSet(String value) {
    StringBuilder stripped = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (!Character.isWhitespace(c)) {
        stripped.append(c);
      }
    }
    String ranges = stripped.toString();
    if (!ranges.matches("\\d{1,3}(?:-\\d{1,3})?(?:,\\d{1,3}(?:-\\d{1,3})?)*")) {
      throw new NumberFormatException(
          "Invalid integer ranges '" + ranges + "', must be formatted like '400-403,405,410-499'");
    }
    int lastSeparator = Math.max(ranges.lastIndexOf(','), ranges.lastIndexOf('-'));
    int maxValue = Integer.parseInt(ranges.substring(lastSeparator + 1));
    BitSet set = new BitSet(maxValue);
    for (int start = 0, end; start < ranges.length(); start = end + 1) {
      end = ranges.indexOf(',', start);
      if (end == -1) {
        end = ranges.length();
      }
      String token = ranges.substring(start, end);
      int separator = token.indexOf('-');
      if (separator == -1) {
        set.set(Integer.parseInt(token));
      } else {
        int left = Integer.parseInt(token.substring(0, separator));
        int right = Integer.parseInt(token.substring(separator + 1));
        set.set(Math.min(left, right), Math.max(left, right) + 1);
      }
    }
    return set;
  }

  /**
   * Normalizes a header name into a tag name: lower case, with whitespace and characters other than
   * letters, digits, {@code _}, {@code -} and {@code /} replaced by {@code _}, surrounding
   * whitespace removed.
   *
   * @param header the header name
   * @return the tag name
   */
  public static String normalizedHeaderTag(String header) {
    if (header.isEmpty()) {
      return "";
    }
    StringBuilder builder = new StringBuilder(header.length());
    int firstNonWhiteSpace = -1;
    int lastNonWhitespace = -1;
    for (int i = 0; i < header.length(); i++) {
      char c = header.charAt(i);
      if (Character.isWhitespace(c)) {
        builder.append('_');
      } else {
        firstNonWhiteSpace = firstNonWhiteSpace == -1 ? i : firstNonWhiteSpace;
        lastNonWhitespace = i;
        if (Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '/') {
          builder.append(Character.toLowerCase(c));
        } else {
          builder.append('_');
        }
      }
    }
    if (firstNonWhiteSpace == -1) {
      return "";
    }
    return builder.substring(firstNonWhiteSpace, lastNonWhitespace + 1);
  }

  /**
   * Trims a string, with {@code null} read as an empty string.
   *
   * @param string the string, or {@code null}
   * @return the trimmed string, empty if the string is {@code null}
   */
  public static String trim(@Nullable String string) {
    return null == string ? "" : string.trim();
  }

  private static void loadMap(Map<String, String> map, String str, char keyValueSeparator) {
    // we know that the str is trimmed and rely on that there is no leading/trailing whitespace
    int start = 0;
    int splitter = str.indexOf(keyValueSeparator, start);
    while (splitter != -1) {
      int nextSplitter = str.indexOf(keyValueSeparator, splitter + 1);
      int nextComma = str.indexOf(',', splitter + 1);
      nextComma = nextComma == -1 ? str.length() : nextComma;
      int nextSpace = str.indexOf(' ', splitter + 1);
      nextSpace = nextSpace == -1 ? str.length() : nextSpace;
      // if we have a delimiter after this splitter, then try to move the splitter forward to
      // allow for tags with ':' in them
      int end = nextComma < str.length() ? nextComma : nextSpace;
      while (nextSplitter != -1 && nextSplitter < end) {
        nextSplitter = str.indexOf(keyValueSeparator, nextSplitter + 1);
      }
      if (nextSplitter == -1) {
        // this is either the end of the string or the next position where the value should be
        // trimmed
        end = nextComma;
        if (nextComma < str.length() - 1) {
          // there are non-space characters after the ','
          throw new IllegalArgumentException("Non white space characters after trailing ','");
        }
      } else {
        if (nextComma < str.length()) {
          end = nextComma;
        } else if (nextSpace < str.length()) {
          end = nextSpace;
        } else {
          // this should not happen
          throw new IllegalArgumentException("Illegal position of split character ':'");
        }
      }
      String key = str.substring(start, splitter).trim();
      if (key.indexOf(',') != -1) {
        throw new IllegalArgumentException("Illegal ',' character in key '" + key + "'");
      }
      String value = str.substring(splitter + 1, end).trim();
      if (value.indexOf(' ') != -1) {
        throw new IllegalArgumentException("Illegal ' ' character in value for key '" + key + "'");
      }
      if (!key.isEmpty() && !value.isEmpty()) {
        map.put(key, value);
      }
      splitter = nextSplitter;
      start = end + 1;
    }
  }

  private static void loadMapWithOptionalMapping(
      Map<String, String> map, String str, @Nullable String defaultPrefix, boolean lowercaseKeys) {
    String prefix = null == defaultPrefix ? "" : defaultPrefix;
    if (!prefix.isEmpty() && !prefix.endsWith(".")) {
      prefix = prefix + ".";
    }
    int start = 0;
    int len = str.length();
    char listChar = str.indexOf(',') == -1 ? ' ' : ',';
    while (start < len) {
      int end = len;
      int listPos = str.indexOf(listChar, start);
      int mapPos = str.indexOf(':', start);
      int delimiter = listPos == -1 ? mapPos : mapPos == -1 ? listPos : Math.min(listPos, mapPos);
      if (delimiter == -1) {
        delimiter = end;
      } else if (delimiter == mapPos) {
        // we're in a mapping, so let's find the next part
        int nextList = str.indexOf(listChar, delimiter + 1);
        if (mapPos == start) {
          // can't have an empty key
          throw new IllegalArgumentException("Illegal empty key at position " + start);
        } else if (nextList != -1) {
          end = nextList;
        }
      } else {
        // delimiter is at listPos, so set end to delimiter
        end = delimiter;
      }

      if (start != end) {
        String key = trimmedHeader(str, start, delimiter, lowercaseKeys);
        if (!key.isEmpty()) {
          String value;
          if (delimiter == mapPos) {
            value = trimmedHeader(str, delimiter + 1, end, false);
            // tags must start with a letter
            if (!value.isEmpty() && !Character.isLetter(value.charAt(0))) {
              throw new IllegalArgumentException(
                  "Illegal tag starting with non letter for key '" + key + "'");
            }
          } else {
            // If wildcard exists, we do not allow other header mappings
            if (key.charAt(0) == '*') {
              map.clear();
              map.put(key, prefix);
              return;
            }
            if (Character.isLetter(key.charAt(0))) {
              value = prefix + normalizedHeaderTag(key);
            } else {
              // tags must start with a letter
              throw new IllegalArgumentException(
                  "Illegal key only tag starting with non letter '" + key + "'");
            }
          }
          if (!value.isEmpty()) {
            map.put(key, value);
          }
        }
      }
      start = end + 1;
    }
  }

  private static String trimmedHeader(String str, int start, int end, boolean lowercase) {
    if (start >= end) {
      return "";
    }
    StringBuilder builder = new StringBuilder(end - start);
    int firstNonWhiteSpace = -1;
    int lastNonWhitespace = -1;
    for (int i = start; i < end; i++) {
      char c = lowercase ? Character.toLowerCase(str.charAt(i)) : str.charAt(i);
      if (Character.isWhitespace(c)) {
        builder.append(' ');
      } else {
        firstNonWhiteSpace = firstNonWhiteSpace == -1 ? i : firstNonWhiteSpace;
        lastNonWhitespace = i;
        builder.append(c);
      }
    }
    if (firstNonWhiteSpace == -1) {
      return "";
    }
    return builder.substring(firstNonWhiteSpace - start, lastNonWhitespace - start + 1);
  }
}
