package datadog.trace.bootstrap.config.provider;

import static datadog.config.internal.ValueParsing.trim;
import static java.util.Collections.emptyMap;

import datadog.config.internal.ValueParsing;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.annotation.Nonnull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class ConfigConverter {

  private static final Logger log = LoggerFactory.getLogger(ConfigConverter.class);

  /**
   * Custom exception for invalid boolean values to maintain backward compatibility. When caught in
   * ConfigProvider, boolean methods should return false instead of default value.
   */
  static class InvalidBooleanValueException extends IllegalArgumentException {
    public InvalidBooleanValueException(String message) {
      super(message);
    }
  }

  private static final ValueOfLookup LOOKUP = new ValueOfLookup();

  /**
   * @param value to parse by tClass::valueOf
   * @param tClass should contain static parsing method "T valueOf(String)"
   * @param <T>
   * @return value == null || value.trim().isEmpty() ? defaultValue : tClass.valueOf(value)
   * @throws NumberFormatException
   */
  static <T> T valueOf(final String value, @Nonnull final Class<T> tClass) {
    Objects.requireNonNull(tClass, "tClass is marked non-null but is null");
    if (value == null || value.trim().isEmpty()) {
      return null;
    }
    try {
      return (T) LOOKUP.get(tClass).invoke(value);
    } catch (final NumberFormatException e) {
      throw e;
    } catch (final IllegalArgumentException e) {
      throw e;
    } catch (final Throwable e) {
      log.debug("Can't parse: ", e);
      throw new NumberFormatException(e.toString());
    }
  }

  @Nonnull
  static List<String> parseList(final String str) {
    return parseList(str, ',');
  }

  @Nonnull
  static List<String> parseList(final String str, final char separator) {
    return ValueParsing.parseList(str, separator);
  }

  @Nonnull
  static Map<String, String> parseMap(final String str, final String settingName) {
    return parseMap(str, settingName, ':');
  }

  @Nonnull
  static Map<String, String> parseMap(
      final String str, final String settingName, final char keyValueSeparator) {
    try {
      return ValueParsing.parseMap(str, keyValueSeparator);
    } catch (IllegalArgumentException e) {
      logInvalidMap(settingName, e.getMessage(), keyValueSeparator);
    } catch (Throwable t) {
      logUnexpectedException(settingName, t);
    }
    return new HashMap<>();
  }

  @Nonnull
  static Map<String, String> parseTraceTagsMap(
      final String str, final char keyValueSeparator, final List<Character> argSeparators) {
    // If we ever want to have default values besides an empty map, this will need to change.
    String trimmed = trim(str);
    if (trimmed.isEmpty()) {
      return emptyMap();
    }
    Map<String, String> map = new HashMap<>();
    loadTraceTagsMap(map, trimmed, keyValueSeparator, argSeparators);
    return map;
  }

  /**
   * This parses a mixed map that can have both key value pairs, and also keys only, that will get
   * values on the form "defaultPrefix.key". See {@link
   * ValueParsing#parseMapWithOptionalMappings(String, String, boolean)}.
   *
   * @param str String to parse
   * @param settingName Name of the setting being parsed
   * @param defaultPrefix Default prefix to add to key ony items
   * @param lowercaseKeys Should the keys be converted to lowercase
   * @return A map containing the parsed key value pairs, empty if the string is invalid
   */
  @Nonnull
  static Map<String, String> parseMapWithOptionalMappings(
      final String str,
      final String settingName,
      final String defaultPrefix,
      boolean lowercaseKeys) {
    try {
      return ValueParsing.parseMapWithOptionalMappings(str, defaultPrefix, lowercaseKeys);
    } catch (IllegalArgumentException e) {
      log.warn(
          "Invalid config for {}. {}. Must match '(key:value|key)([ ,](key:value|key))*'.",
          settingName,
          e.getMessage());
    } catch (Throwable t) {
      logUnexpectedException(settingName, t);
    }
    return new HashMap<>();
  }

  @Nonnull
  static Map<String, String> parseOrderedMap(final String str, final String settingName) {
    try {
      return ValueParsing.parseOrderedMap(str);
    } catch (IllegalArgumentException e) {
      logInvalidMap(settingName, e.getMessage(), ':');
    } catch (Throwable t) {
      logUnexpectedException(settingName, t);
    }
    return new LinkedHashMap<>();
  }

  private static void logInvalidMap(String settingName, String reason, char keyValueSeparator) {
    log.warn(
        "Invalid config for {}. {}. Must match "
            + "'key1{}value1,key2{}value2' or "
            + "'key1{}value1 key2{}value2'.",
        settingName,
        reason,
        keyValueSeparator,
        keyValueSeparator,
        keyValueSeparator,
        keyValueSeparator);
  }

  private static void logUnexpectedException(String settingName, Throwable t) {
    log.warn("Unexpected exception during config parsing of {}.", settingName, t);
  }

  @Nonnull
  static BitSet parseIntegerRangeSet(@Nonnull String str, final String settingName)
      throws NumberFormatException {
    try {
      return ValueParsing.parseIntegerRangeSet(str);
    } catch (NumberFormatException e) {
      log.warn(
          "Invalid config for {}: '{}'. Must be formatted like '400-403,405,410-499'.",
          settingName,
          str);
      throw e;
    }
  }

  public static Boolean booleanValueOf(String value) {
    try {
      return ValueParsing.parseBoolean(value);
    } catch (IllegalArgumentException e) {
      // Throw custom exception for invalid boolean values to maintain backward compatibility
      throw new InvalidBooleanValueException(e.getMessage());
    }
  }

  private static class ValueOfLookup extends ClassValue<MethodHandle> {
    private static final MethodHandles.Lookup PUBLIC_LOOKUP = MethodHandles.publicLookup();

    @Override
    protected MethodHandle computeValue(Class<?> type) {
      try {
        if (Boolean.class.equals(type)) {
          return MethodHandles.lookup()
              .findStatic(
                  ConfigConverter.class,
                  "booleanValueOf",
                  MethodType.methodType(Boolean.class, String.class));
        }

        return PUBLIC_LOOKUP.findStatic(type, "valueOf", MethodType.methodType(type, String.class));
      } catch (final NoSuchMethodException | IllegalAccessException e) {
        log.debug("Can't invoke or access 'valueOf': ", e);
        throw new RuntimeException(e);
      }
    }
  }

  private static void loadTraceTagsMap(
      Map<String, String> map, String str, char keyValueSeparator, List<Character> argSeparators) {
    int start = 0;
    int splitter = str.indexOf(keyValueSeparator, start);
    char argSeparator = '\0';
    int argSeparatorInd = -1;

    // Given a list of separators ordered by priority, find the first (highest priority) separator
    // that appears in the string and store its value and first occurrence in the string
    for (Character sep : argSeparators) {
      argSeparatorInd = str.indexOf(sep);
      if (argSeparatorInd != -1) {
        argSeparator = sep;
        break;
      }
    }
    while (start < str.length()) {
      // next splitter after the next argSeparator
      int nextSplitter =
          argSeparatorInd == -1 ? -1 : str.indexOf(keyValueSeparator, argSeparatorInd + 1);
      int nextArgSeparator =
          argSeparatorInd == -1 ? -1 : str.indexOf(argSeparator, argSeparatorInd + 1);
      int end = argSeparatorInd == -1 ? str.length() : argSeparatorInd;

      if (start >= end) { // the character is only the delimiter
        start = end + 1;
        splitter = nextSplitter;
        argSeparatorInd = nextArgSeparator;
        continue;
      }

      String key;
      String value;
      if (splitter >= end || splitter == -1) {
        // only key, no value; either due end of string or substring not having splitter
        key = str.substring(start, end).trim();
        value = "";
      } else {
        key = str.substring(start, splitter).trim();
        value = str.substring(splitter + 1, end).trim();
      }
      if (!key.isEmpty()) {
        map.put(key, value);
      }
      splitter = nextSplitter;
      argSeparatorInd = nextArgSeparator;
      start = end + 1;
    }
  }
}
