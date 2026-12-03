package datadog.config.internal;

import static datadog.config.internal.ValueParsing.parseMap;
import static datadog.config.internal.ValueParsing.parseMapWithOptionalMappings;

import datadog.config.ValueParser;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import javax.annotation.Nullable;

/** The format of a map value, used to convert it and to merge it across sources. */
public final class MapFormat {
  /** {@code key:value} entries, as {@link ValueParsing#parseMap(String, char)} parses them. */
  public static final MapFormat KEY_VALUE = keyValue(':');

  /** {@code key:value} entries in configured order, as {@link ValueParsing#parseOrderedMap}. */
  public static final MapFormat ORDERED =
      new MapFormat(ValueParsing::parseOrderedMap, LinkedHashMap::new);

  private final ValueParser<Map<String, String>> parser;
  private final Supplier<Map<String, String>> mergedMapFactory;

  private MapFormat(
      ValueParser<Map<String, String>> parser, Supplier<Map<String, String>> mergedMapFactory) {
    this.parser = parser;
    this.mergedMapFactory = mergedMapFactory;
  }

  /**
   * Returns the format of {@code key<separator>value} entries.
   *
   * @param keyValueSeparator the separator between a key and its value
   * @return the format, as {@link ValueParsing#parseMap(String, char)} parses it
   */
  public static MapFormat keyValue(char keyValueSeparator) {
    return new MapFormat(value -> parseMap(value, keyValueSeparator), HashMap::new);
  }

  /**
   * Returns the format of header mappings, where a key without a value maps to a tag name derived
   * from the key.
   *
   * @param defaultPrefix the prefix of the tag names derived from keys, or {@code null} for none
   * @param lowercaseKeys whether the keys are converted to lower case
   * @return the format, as {@link ValueParsing#parseMapWithOptionalMappings} parses it
   */
  public static MapFormat optionalMappings(@Nullable String defaultPrefix, boolean lowercaseKeys) {
    return new MapFormat(
        value -> parseMapWithOptionalMappings(value, defaultPrefix, lowercaseKeys), HashMap::new);
  }

  /**
   * Parses a raw value.
   *
   * @param value the raw value
   * @return the parsed entries, empty if the value is blank
   * @throws RuntimeException if the value does not have this format
   */
  Map<String, String> parse(String value) {
    return this.parser.parse(value);
  }

  /**
   * Creates the map that collects the entries merged across sources.
   *
   * @return a new empty map, which keeps the entry order if this format does
   */
  Map<String, String> newMergedMap() {
    return this.mergedMapFactory.get();
  }
}
