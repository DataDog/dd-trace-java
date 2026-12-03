package datadog.config.processor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The parsing rules of the config component's {@code ValueParsing} that the processor applies to
 * declared defaults, copied since the processor cannot depend on the component. {@code
 * ValueRulesTest} checks them against the runtime source.
 */
final class ValueRules {
  private static final Pattern WHITESPACE = Pattern.compile("\\p{javaWhitespace}");
  private static final Pattern INTEGER_RANGES =
      Pattern.compile("\\d{1,3}(?:-\\d{1,3})?(?:,\\d{1,3}(?:-\\d{1,3})?)*");

  private ValueRules() {}

  /**
   * Parses a boolean as {@code ValueParsing.parseBoolean} does.
   *
   * @param value the raw value
   * @return the boolean
   * @throws IllegalArgumentException if the value is not a boolean
   */
  static boolean parseBoolean(String value) {
    if (value.equals("1") || value.equalsIgnoreCase("true")) {
      return true;
    }
    if (value.equals("0") || value.equalsIgnoreCase("false")) {
      return false;
    }
    throw new IllegalArgumentException(value);
  }

  /**
   * Returns the enum constant name that {@code ValueParsing.parseEnum} looks up for a value.
   *
   * @param value the raw value
   * @return the constant name
   */
  static String enumConstant(String value) {
    return value.replace('/', '_').toUpperCase(Locale.ROOT);
  }

  /**
   * Tells whether {@code ValueParsing.parseIntegerRangeSet} accepts a value.
   *
   * @param value the raw value
   * @return whether the value has the integer ranges format
   */
  static boolean isIntegerRanges(String value) {
    return INTEGER_RANGES.matcher(WHITESPACE.matcher(value).replaceAll("")).matches();
  }

  /**
   * Parses comma-separated items as {@code ValueParsing.parseList} does.
   *
   * @param value the raw value
   * @return the items, each trimmed, empty if the value is blank
   */
  static List<String> parseList(String value) {
    String trimmed = value.trim();
    if (trimmed.isEmpty()) {
      return Collections.emptyList();
    }
    List<String> items = new ArrayList<>();
    for (String item : trimmed.split(",", -1)) {
      items.add(item.trim());
    }
    return items;
  }
}
